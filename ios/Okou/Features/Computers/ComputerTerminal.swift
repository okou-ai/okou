import GhosttyTerminal
import SwiftUI
import Synchronization
import UIKit

/// Ghostty can deliver input from its IO thread. Stamp it before the main-queue
/// hop so a late callback cannot cross a snapshot, session or control change.
private final class TerminalInputPermission: Sendable {
  private let period = Mutex<UUID?>(nil)

  var current: UUID? { period.withLock { $0 } }

  func set(_ allowed: Bool) {
    period.withLock {
      if !allowed { $0 = nil } else if $0 == nil { $0 = UUID() }
    }
  }
}

private final class RemoteTerminalView: UITerminalView {
  var canType = false
  override var canBecomeFirstResponder: Bool { canType }
  private(set) var isResigning = false
  private var keys: ComputerTerminalKeys?
  private var bar: ComputerKeyBar?
  private var navigation: UIView?

  override var inputAccessoryView: UIView? { bar }
  override var inputView: UIView? { navigation }

  override func becomeFirstResponder() -> Bool {
    guard canType else { return false }
    if keys == nil {
      let keys = ComputerTerminalKeys { [weak self] press in
        guard let self, self.canType, self.isFirstResponder else { return }
        self.sendKey(press)
      }
      self.keys = keys
      bar = ComputerKeyBar(keys: keys, responder: self) { [weak self, weak keys] panel in
        guard let self, let keys, self.keys === keys else { return }
        self.navigation = panel
      }
    }
    guard super.becomeFirstResponder() else {
      endKeyboard()
      return false
    }
    return true
  }

  private func endKeyboard() {
    keys?.close()
    keys = nil
    bar = nil
    navigation = nil
  }

  private func handle(_ text: String) -> Bool {
    guard canType, isFirstResponder, markedTextRange == nil,
      UITextInputContext.current()?.isDictationInputExpected != true
    else { return false }
    return keys?.handle(text) == true
  }

  override func insertText(_ text: String) {
    if !handle(text) { super.insertText(text) }
  }

  override func replace(_ range: UITextRange, withText text: String) {
    if !handle(text) { super.replace(range, withText: text) }
  }

  override func deleteBackward() {
    if !handle("\u{7f}") { super.deleteBackward() }
  }

  override func resignFirstResponder() -> Bool {
    // UIKit can announce the dismissal before it clears isFirstResponder.
    isResigning = true
    defer { isResigning = false }
    guard super.resignFirstResponder() else { return false }
    endKeyboard()
    return true
  }
}

/// One host-managed terminal. No process is launched on the phone.
@MainActor
final class ComputerTerminal: UIView, TerminalSurfaceGridResizeDelegate {
  private weak var stream: ComputerStream?
  private let resume: String
  private var session: ComputerTerminalSession?
  private var terminal: RemoteTerminalView?
  private var backend: InMemoryTerminalSession?
  private var permission = TerminalInputPermission()
  private var remoteGrid: ComputerTerminalSession.Grid?
  private var metrics: TerminalGridMetrics?
  private var grid = ComputerTerminalGrid()
  private var pendingReplay: Data?
  private var wantsControl = false
  private lazy var controller = TerminalController(
    configuration: TerminalConfiguration.default
      .fontSize(13).windowPaddingX(0).windowPaddingY(0)
      .custom("clipboard-read", "deny").custom("clipboard-write", "deny"))

  init(stream: ComputerStream, resume: String) {
    self.stream = stream
    self.resume = resume
    super.init(frame: .zero)
    clipsToBounds = true
    backgroundColor = .black
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { nil }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    if window != nil { setNeedsLayout() }
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    guard window != nil, !bounds.isEmpty else { return }
    if session == nil { stream?.start(self) }
    layoutTerminal()
  }

  func run(_ channel: ComputerChannel) async throws {
    try Task.checkCancellation()
    guard stream?.isActive(self) == true else { throw CancellationError() }
    let active = ComputerTerminalSession(
      resume: resume, write: channel.write,
      update: { [weak self] frame in self?.stream?.update(frame) },
      display: { [weak self] event in self?.render(event) })
    session = active
    active.start()
    while session === active {
      // Bound live output without losing bytes when the renderer falls behind.
      while let backend, backend.pendingOutputByteCount > 524_288 {
        try await Task.sleep(for: .milliseconds(8))
      }
      let message = try await channel.message()
      try Task.checkCancellation()
      guard session === active else { return }
      try active.receive(message)
      if let remoteGrid, grid.applied != remoteGrid || pendingReplay != nil {
        // Hold the channel here so even the first live packet follows the replay.
        try await grid.wait(for: remoteGrid)
        try Task.checkCancellation()
        guard session === active else { return }
        if let replay = pendingReplay, let backend {
          pendingReplay = nil
          backend.receiveReplay(replay)
          guard backend.waitForPendingOutput() else { throw ComputerConnectionFailure.disconnected }
          if wantsControl { enableControl() }
        }
      }
    }
  }

  var hasKeyboardFocus: Bool {
    guard let terminal else { return false }
    return terminal.isFirstResponder && !terminal.isResigning
  }

  func send(_ action: String, _ value: String) {
    if action == "interrupt" {
      guard let terminal, terminal.canType else { return }
      terminal.sendKey(TerminalKeyPress(.c, modifiers: .ctrl))
    } else if action == "keyboard" {
      guard let terminal, terminal.canType else { return }
      if terminal.isFirstResponder {
        terminal.resignFirstResponder()
      } else {
        terminal.becomeFirstResponder()
      }
    } else {
      session?.send(action, value)
    }
  }

  func close() {
    session?.close()
    session = nil
    stream = nil
    removeFromSuperview()
  }

  private func render(_ event: ComputerTerminalSession.Display) {
    switch event {
    case .snapshot(let size, let replay):
      mount(size, replay: replay)
    case .output(let bytes):
      backend?.receive(bytes)
    case .size(let size):
      remoteGrid = size
      layoutTerminal()
    case .control(let allowed):
      wantsControl = allowed
      if !allowed {
        permission.set(false)
        terminal?.canType = false
        terminal?.resignFirstResponder()
      } else if pendingReplay == nil {
        enableControl()
      }
    case .clear:
      clear()
    }
  }

  private func enableControl() {
    permission.set(true)
    terminal?.canType = true
    remoteGrid = nil
    layoutTerminal()
    resizeHost()
  }

  private func mount(_ size: ComputerTerminalSession.Grid, replay: Data) {
    clear()
    remoteGrid = size
    pendingReplay = replay
    grid = ComputerTerminalGrid()
    let access = TerminalInputPermission()
    permission = access
    let backend = InMemoryTerminalSession(
      write: { [weak self] bytes in
        guard let period = access.current else { return }
        DispatchQueue.main.async { [weak self] in
          guard let self, access.current == period, self.stream?.isActive(self) == true else {
            return
          }
          self.session?.input(bytes)
        }
      },
      resize: { [weak self] viewport in
        DispatchQueue.main.async { [weak self] in
          guard let self, self.permission === access else { return }
          self.grid.confirm(.init(columns: Int(viewport.columns), rows: Int(viewport.rows)))
          self.resizeHost()
        }
      })
    self.backend = backend
    let terminal = RemoteTerminalView(frame: bounds)
    self.terminal = terminal
    terminal.isAccessibilityElement = true
    terminal.accessibilityIdentifier = "computer-terminal"
    terminal.accessibilityLabel = computerText("Terminal")
    terminal.delegate = self
    terminal.configuration = TerminalSurfaceOptions(backend: .inMemory(backend))
    terminal.controller = controller
    addSubview(terminal)
    terminal.layoutIfNeeded()
    // The host grid can end above the bottom of the viewer in portrait.
    backgroundColor = UIColor(Color(controller.backgroundColor))
    layoutTerminal()
  }

  private func clear() {
    grid.finish()
    pendingReplay = nil
    wantsControl = false
    permission.set(false)
    terminal?.canType = false
    terminal?.resignFirstResponder()
    terminal?.delegate = nil
    terminal?.controller = nil
    terminal?.removeFromSuperview()
    backend?.discardPendingOutput()
    backend = nil
    terminal = nil
    remoteGrid = nil
    metrics = nil
  }

  func terminalDidResize(_ size: TerminalGridMetrics) {
    metrics = size
    if remoteGrid != nil { setNeedsLayout() }
  }

  private func resizeHost() {
    guard terminal?.canType == true, let size = grid.applied, stream?.isActive(self) == true else {
      return
    }
    session?.resize(columns: size.columns, rows: size.rows)
  }

  /// Keep the host's exact grid while watching. Reflowing 80 columns into
  /// the phone width would corrupt cursor addressing in full-screen programs.
  private func layoutTerminal() {
    let viewport = bounds.insetBy(dx: OkouSpace.sm, dy: OkouSpace.xs)
    guard let terminal, viewport.width > 0, viewport.height > 0 else { return }
    var size = viewport.size
    if let remoteGrid, let metrics, metrics.cellWidthPixels > 0, metrics.cellHeightPixels > 0 {
      let scale = window?.screen.nativeScale ?? traitCollection.displayScale
      size = CGSize(
        width: (CGFloat(remoteGrid.columns) * CGFloat(metrics.cellWidthPixels) + 0.5) / scale,
        height: (CGFloat(remoteGrid.rows) * CGFloat(metrics.cellHeightPixels) + 0.5) / scale)
    }
    let ratio = min(1, viewport.width / size.width, viewport.height / size.height)
    terminal.bounds = CGRect(origin: .zero, size: size)
    terminal.center = CGPoint(x: viewport.midX, y: viewport.minY + size.height * ratio / 2)
    terminal.transform = CGAffineTransform(scaleX: ratio, y: ratio)
    terminal.layoutIfNeeded()
  }
}
