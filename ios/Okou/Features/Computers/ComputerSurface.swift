import ChatData
import CoreVideo
import SwiftUI

extension EnvironmentValues {
  @Entry var computerOrientation: ComputerOrientation?
}

/// SwiftUI can install a forwarding scene delegate. Share the actual app
/// delegate's orientation policy with the presented viewer through SwiftUI.
@MainActor
final class ComputerOrientation {
  // UIKit can query the app delegate before a window exists. iPadOS owns rotation
  // even when the current window is as narrow as a phone.
  static var followsSystemRotation: Bool { UIDevice.current.userInterfaceIdiom == .pad }

  typealias Failure = @Sendable (any Error) -> Void
  typealias GeometryRequest =
    @MainActor (UIWindowScene, UIInterfaceOrientationMask, @escaping Failure) -> Void

  private let requestGeometryUpdate: GeometryRequest
  private weak var viewer: UIView?
  private weak var landscapeWindow: UIWindow?
  private var requestID: UUID?

  init(
    requestGeometryUpdate: @escaping GeometryRequest = { scene, mask, failure in
      #if DEBUG || STAGING
        if ComputerPicturePreview.enabled,
          ProcessInfo.processInfo.arguments.contains("--computer-deny-rotation")
        {
          DispatchQueue.global().async { failure(CocoaError(.userCancelled)) }
          return
        }
      #endif
      scene.requestGeometryUpdate(.iOS(interfaceOrientations: mask), errorHandler: failure)
    }
  ) {
    self.requestGeometryUpdate = requestGeometryUpdate
  }

  func supportedOrientations(for window: UIWindow?) -> UIInterfaceOrientationMask {
    if Self.followsSystemRotation { return .all }
    guard viewer != nil, let landscapeWindow,
      window == nil || window === landscapeWindow
    else { return .portrait }
    return .landscape
  }

  func rotate(_ view: UIView, landscape: Bool, failed: @escaping @MainActor () -> Void) {
    let window = view.window ?? (viewer === view ? landscapeWindow : nil)
    guard !Self.followsSystemRotation, let window, let scene = window.windowScene else {
      failed()
      return
    }
    let id = UUID()
    requestID = id
    viewer = view
    landscapeWindow = landscape ? window : nil
    var controller = window.rootViewController
    while let current = controller {
      current.setNeedsUpdateOfSupportedInterfaceOrientations()
      controller = current.presentedViewController
    }
    let mask: UIInterfaceOrientationMask = landscape ? .landscape : .portrait
    // UIKit can report denial off the main queue. A MainActor callback would
    // trap at entry before it could dispatch recovery to the main queue.
    requestGeometryUpdate(scene, mask) { @Sendable [weak self, weak window] _ in
      DispatchQueue.main.async { [weak self, weak window] in
        guard let self, self.requestID == id else { return }
        let view = self.viewer
        self.reset()
        window?.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
        if let window, view?.window === window { failed() }
      }
    }
  }

  func release(_ view: UIView) {
    guard viewer === view else { return }
    if landscapeWindow != nil { rotate(view, landscape: false) {} }
    reset()
  }

  private func reset() {
    requestID = nil
    viewer = nil
    landscapeWindow = nil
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

  func send(_ action: String, _ value: String = "") {
    stream?.send(action, value: value)
  }
}

struct ComputerFrame: Equatable {
  var phase = "connecting"
  var replacedBy: DesktopController?
  var ids: [String] = []
  var titles: [String: String] = [:]
  var current = ""
  var control = false

  var canType: Bool { phase == "controlling" || (phase == "ready" && control && !current.isEmpty) }

  var failure: String? {
    switch phase {
    case "connecting", "watching", "controlling", "ready": nil
    case "replaced": computerText("\((replacedBy ?? .other).name) took control of this desktop.")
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
  let keyboard: Bool
  let trackpad: Bool

  func makeCoordinator() -> ComputerStream { stream }

  func makeUIView(context: Context) -> UIView {
    stream.attach(orientation: orientation)
  }

  func updateUIView(_ view: UIView, context: Context) {
    stream.viewport?.avoidKeyboard(keyboard)
    stream.viewport?.useTrackpad(trackpad && stream.frame.canType)
    (view as? ComputerTerminalContainer)?.update(stream.frame)
  }

  static func dismantleUIView(_ view: UIView, coordinator: ComputerStream) {
    coordinator.detach(view)
  }
}

/// Move the whole row with the keyboard so a button's press feedback cannot
/// change its position. The terminal ends at the same row, including during dismissal.
private final class ComputerTerminalContainer: UIView {
  private let terminal: ComputerTerminal
  private let tools = UIStackView()
  private let keyboard = UIButton(type: .system)
  private let interrupt = UIButton(type: .system)
  private var canType = false
  private lazy var restingEdge = tools.bottomAnchor.constraint(equalTo: bottomAnchor)

  init(terminal: ComputerTerminal, input: ComputerInput) {
    self.terminal = terminal
    super.init(frame: .zero)
    backgroundColor = UIColor(OkouColor.background)
    let create = UIButton(type: .system)
    configure(create, title: computerText("New terminal")) { input.send("create") }
    configure(keyboard, title: computerText("Keyboard")) { input.send("keyboard") }
    tools.addArrangedSubview(create)
    tools.addArrangedSubview(UIView())
    configure(interrupt, title: "Ctrl+C") { input.send("interrupt") }
    tools.addArrangedSubview(interrupt)
    tools.addArrangedSubview(keyboard)
    tools.spacing = OkouSpace.sm
    terminal.translatesAutoresizingMaskIntoConstraints = false
    tools.translatesAutoresizingMaskIntoConstraints = false
    addSubview(terminal)
    addSubview(tools)
    let keyboardEdge = tools.bottomAnchor.constraint(equalTo: keyboardLayoutGuide.topAnchor)
    keyboardEdge.priority = .defaultHigh
    NSLayoutConstraint.activate([
      terminal.topAnchor.constraint(equalTo: topAnchor),
      terminal.leadingAnchor.constraint(equalTo: leadingAnchor),
      terminal.trailingAnchor.constraint(equalTo: trailingAnchor),
      terminal.bottomAnchor.constraint(equalTo: tools.topAnchor, constant: -OkouSpace.sm),
      tools.leadingAnchor.constraint(equalTo: leadingAnchor, constant: OkouSpace.lg),
      tools.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -OkouSpace.lg),
      tools.heightAnchor.constraint(greaterThanOrEqualToConstant: OkouControl.minimumTarget),
      keyboardEdge, restingEdge
    ])
    let notifications = [
      UIResponder.keyboardWillChangeFrameNotification, UIResponder.keyboardWillHideNotification
    ]
    for name in notifications {
      NotificationCenter.default.addObserver(
        self, selector: #selector(keyboardWillChangeFrame(_:)), name: name, object: nil)
    }
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { nil }

  func update(_ frame: ComputerFrame) {
    tools.isHidden = frame.phase != "ready"
    canType = frame.canType
    interrupt.isHidden = !canType
    keyboard.isHidden = !canType || !restingEdge.isActive
  }

  @objc private func keyboardWillChangeFrame(_ notification: Notification) {
    // On dismissal the guide can still reserve the input accessory, even after the
    // keys disappear. Return to the safe-area edge in the same keyboard animation.
    let resting = !terminal.hasKeyboardFocus
    guard window != nil, restingEdge.isActive != resting else { return }
    restingEdge.isActive = resting
    keyboard.isHidden = !canType || !resting
    guard
      let duration = notification.userInfo?[UIResponder.keyboardAnimationDurationUserInfoKey]
        as? Double,
      let curve = notification.userInfo?[UIResponder.keyboardAnimationCurveUserInfoKey] as? UInt
    else { return }
    let options = UIView.AnimationOptions(rawValue: curve << 16)
      .union([.beginFromCurrentState, .allowUserInteraction])
    UIView.animate(withDuration: duration, delay: 0, options: options) {
      self.layoutIfNeeded()
    }
  }

  private func configure(_ button: UIButton, title: String, action: @escaping () -> Void) {
    button.setTitle(title, for: .normal)
    button.enableOkouPointerInteraction()
    button.tintColor = UIColor(OkouColor.foreground)
    button.titleLabel?.font = UIFontMetrics(forTextStyle: .subheadline).scaledFont(
      for: OkouTypography.font(ofSize: 15, weight: .medium))
    button.titleLabel?.adjustsFontForContentSizeCategory = true
    button.titleLabel?.numberOfLines = 0
    button.addAction(UIAction { _ in action() }, for: .primaryActionTriggered)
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
  var hasVideo: Bool { desktop?.hasVideo == true }
  var displays: ComputerDisplays? { desktop?.displays }
  var selectedDisplay: ComputerDisplays.Monitor? { desktop?.selected }
  private(set) var quality: DesktopQuality
  let performance = DesktopPerformance()
  private(set) var clipboard: ComputerClipboard?
  var scale: CGFloat = 1
  var zoomed: Bool { scale > 1 }
  var panning = false
  private var decoder = ComputerVideoDecoder()
  private let resume: String
  private var watching: Bool
  private var terminal: ComputerTerminal?
  private(set) var desktop: ComputerDesktopInput?
  private var closed = false
  private var opening: Task<Void, Never>?

  var mode: ChatComputer.Mode { selection.mode }
  var session: ChatComputer.Session? { selection.computer.session(mode) }

  init(
    resources: RemoteDeviceResources, selection: ComputerSelection,
    watching: Bool = false, quality: DesktopQuality = .fullHD
  ) {
    self.resources = resources
    self.selection = selection
    self.watching = watching
    self.quality = quality
    resume = selection.computer.connection.flatMap { resources.viewer.recentTerminals[$0.id] } ?? ""
  }

  func attach(orientation: ComputerOrientation?) -> UIView {
    guard !closed, let resources else { return UIView() }
    resources.viewer.mount(self)
    input.orientation = orientation
    input.stream = self
    switch mode {
    case .desktop:
      let container = UIView()
      let surface = viewport ?? ComputerViewport(stream: self)
      viewport = surface
      input.view = surface
      surface.frame = container.bounds
      surface.autoresizingMask = [.flexibleWidth, .flexibleHeight]
      container.addSubview(surface)
      return container
    case .terminal:
      let client = terminal ?? ComputerTerminal(stream: self, resume: resume)
      terminal = client
      input.view = client
      return ComputerTerminalContainer(terminal: client, input: input)
    }
  }

  func detach(_ container: UIView) {
    guard let view = input.view, view.superview === container else { return }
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
    if mode == .terminal, !value.current.isEmpty, let session {
      resources?.viewer.recentTerminals[session.connectionID] = value.current
    }
    if !value.canType { clipboard?.close() }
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
    if case .stream = request, let scene = view.window?.windowScene,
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
      handoff = nil
    }
    for await decision in stream { return decision }
    return false
  }

  func start(_ view: UIView) {
    guard view === input.view, opening == nil, !closed, let session else { return }
    opening = Task { [weak self, weak view] in
      guard let self, let view else { return }
      do {
        #if DEBUG || STAGING
          if ComputerPicturePreview.enabled || ComputerPicturePreview.workspaceClient != nil {
            if let terminal {
              guard let resources else { throw CancellationError() }
              try await terminal.run(resources.viewer.terminalPreview(for: session.connectionID))
            } else {
              try await preview()
            }
            return
          }
        #endif
        let data = try await authorize(in: view, request: .connect)
        let tunnel = ComputerTunnel(
          offer: try ComputerOffer.parse(data, host: session.connectionID),
          version: Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString")
            as? String ?? "ios",
          authorize: { id in
            try await self.authorize(in: view, request: .stream(sessionID: id))
          },
          viewer: viewer(), quality: quality,
          controller: UIDevice.current.userInterfaceIdiom == .pad ? .tablet : .phone,
          confirm: { [weak self] owner in await self?.confirm(owner.name) ?? false })
        try await tunnel.run()
        throw ComputerConnectionFailure.disconnected
      } catch {
        guard !Task.isCancelled, !closed else { return }
        fail(error)
      }
    }
  }

  private func viewer() -> ComputerTunnel.Viewer {
    if let terminal {
      return .terminal { channel in try await terminal.run(channel) }
    }
    return .desktop(
      display: { format, data, key in
        try await self.display(format, data: data, key: key)
      },
      connected: { format, channel, link in
        try await self.enable(format, write: channel.write, link: link, inherited: link.inherited)
      },
      configure: { try await self.configure($0) })
  }

  private func display(_ format: DesktopFormat, data: Data, key: Bool) async throws {
    let picture = try await decoder.decode(data, codec: format.codec, key: key)
    try Task.checkCancellation()
    guard !closed, let viewport, resources?.viewer.current === self else {
      throw CancellationError()
    }
    guard desktop?.awaitingSelection != true else { return }
    if let displays {
      guard displays.active != 0, CVPixelBufferGetWidth(picture.image) == displays.width,
        CVPixelBufferGetHeight(picture.image) == displays.height
      else { throw ComputerConnectionFailure.invalidVideo }
    }
    try viewport.display(picture, paused: pip.paused)
  }

  func didEnqueuePicture() {
    performance.enqueue()
    guard !hasVideo, let desktop, let viewport else { return }
    let control = frame.phase == "connecting" ? !watching : frame.canType
    guard desktop.present(control: control) else { return }
    viewport.input = desktop
    update(ComputerFrame(phase: control ? "controlling" : "watching"))
  }

  private func enable(
    _ format: DesktopFormat, write: @escaping @Sendable (Data) async throws -> Void,
    link: DesktopLink? = nil, supportsPrivacy: Bool = false, inherited: ComputerPrivacy.Style? = nil
  ) throws -> ComputerDesktopInput {
    try Task.checkCancellation()
    guard let viewport, isActive(viewport) else { throw CancellationError() }
    let viewer = resources?.viewer
    let host = selection.id
    if inherited != nil { watching = false }
    let saved = viewer?.privacyScreens[host]
    let privacy =
      (link?.privacy ?? supportsPrivacy)
      ? ComputerPrivacy(
        saved: saved, inherited: inherited,
        remember: { [weak viewer] style in
          viewer?.privacyScreens[host] = style == .off ? nil : style
        },
        locked: { [weak self] in self?.update(ComputerFrame(phase: "watching")) })
      : nil
    let desktop = ComputerDesktopInput(
      format: format, watching: true, privacy: privacy, write: write,
      disconnected: { [weak self] in self?.update(ComputerFrame(phase: "disconnected")) })
    self.desktop = desktop
    if inherited == nil, let saved { desktop.setPrivacyScreen(saved) }
    performance.path = link?.path
    if let connect = link?.clipboard { clipboard = ComputerClipboard(connect: connect) }
    return desktop
  }

  func changeQuality(_ next: DesktopQuality) {
    guard acceptsInput, quality != next, desktop?.changeQuality(next) == true else { return }
    quality = next
    update(ComputerFrame(phase: "watching"))
    viewport?.resetDisplay()
  }

  func selectDisplay(_ id: Int) {
    guard !closed, let viewport, isActive(viewport), !pip.starting, !pip.retainsViewer,
      desktop?.select(id) == true
    else { return }
    clipboard?.close()
    viewport.resetDisplay()
  }

  private func configure(_ next: ComputerDisplays) throws -> ComputerDesktopInput.DisplayChange {
    guard !closed, let desktop else { throw CancellationError() }
    let change = try desktop.configure(next, quality: quality)
    if change != .unchanged {
      clipboard?.close()
      viewport?.resetDisplay()
      decoder = ComputerVideoDecoder()
    }
    return change
  }

  #if DEBUG || STAGING
    private func previewCommand(_ packet: Data) throws {
      guard ComputerPicturePreview.enabled, let displays, let desktop else { return }
      if packet.count == 2, packet.first == 8, let style = packet.last {
        if desktop.privacy?.current == .off && style != 0 {
          _ = try configure(
            ComputerPicturePreview.displays(
              id: displays.active, selection: displays.selection, epoch: displays.epoch + 1))
        }
        try desktop.receivePrivacy(Data([style, 0]))
      } else if packet.first == 4 || packet.first == 9 {
        let id =
          packet.first == 4 ? packet.dropFirst().reduce(0) { $0 << 8 | Int($1) } : displays.active
        _ = try configure(
          ComputerPicturePreview.displays(
            id: id, selection: displays.selection + 1, epoch: displays.epoch + 1))
      }
    }

    private func preview() async throws {
      let format = DesktopFormat(width: 112, height: 64, codec: 1, pixelScroll: true)
      guard let viewport else { throw CancellationError() }
      let input = ComputerPicturePreview.input(on: viewport)
      let peer = ComputerPicturePreview.handoffPeer
      let inherited = try await peer?.claimDesktop { [weak self] owner in
        await self?.confirm(owner.name) ?? false
      }
      _ = try enable(
        format,
        write: { [weak self] packet in
          await input(packet)
          try await self?.previewCommand(packet)
        }, supportsPrivacy: ComputerPicturePreview.enabled, inherited: inherited)
      if ComputerPicturePreview.enabled {
        _ = try configure(ComputerPicturePreview.displays(id: 1, selection: 0))
        performance.path = { ComputerPath(direct: true, milliseconds: 22) }
        clipboard = ComputerClipboard { ComputerClipboardPreview().pipe }
      }
      while !closed {
        for frame in ComputerPicturePreview.frames {
          try Task.checkCancellation()
          guard let bytes = Data(base64Encoded: frame) else {
            throw ComputerConnectionFailure.invalidVideo
          }
          try await display(format, data: bytes, key: true)
          try await Task.sleep(for: .milliseconds(700))
          if ComputerPicturePreview.replaced {
            try await peer?.receivePicture(
              first: false, displaySwitch: true, display: { _, _ in }, acknowledge: {})
          }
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

  var acceptsInput: Bool {
    guard let view = input.view else { return false }
    return isActive(view) && !pip.starting && !pip.retainsViewer
  }

  fileprivate func send(_ action: String, value: String) {
    guard acceptsInput else { return }
    if let terminal {
      terminal.send(action, value)
      return
    }
    guard hasVideo, let desktop else { return }
    switch action {
    case "control":
      viewport?.cancelGestures()
      desktop.control(!desktop.controlling)
      update(ComputerFrame(phase: desktop.controlling ? "controlling" : "watching"))
    case "zoom": viewport?.toggleZoom()
    default: break
    }
  }

  func fail(_ error: Error? = nil) {
    guard !closed else { return }
    let api = error as? APIClientError
    let phase: String
    switch error as? ComputerConnectionFailure {
    case .replaced(let device):
      update(ComputerFrame(phase: "replaced", replacedBy: device))
      return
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
          phase = hasVideo || frame.phase == "ready" ? "disconnected" : "connectionFailed"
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
    clipboard?.close()
    clipboard = nil
    performance.path = nil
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
