import AppKit
import GhosttyTerminal
import OkouCore
import SwiftUI
import os

/// The in-memory backend has no local shell. Rebuild the surface for each
/// snapshot so buffered output, selection and callbacks cannot cross PTYs.
@MainActor
final class TerminalConsole: NSScrollView, TerminalSurfaceGridResizeDelegate {
  private weak var terminal: RemoteTerminal?
  private var surface: AppTerminalView?
  private var backend: InMemoryTerminalSession?
  private var metrics: TerminalGridMetrics?
  private var viewport: InMemoryTerminalViewport?
  private var hostGrid: RemoteTerminal.Grid?
  private var sharedGridFrame: NSSize?
  private var snapshot: Data?
  private var generation = UUID()
  private var wantsControl = false
  private var permission = OSAllocatedUnfairLock<UUID?>(initialState: nil)
  private lazy var controller = TerminalController(
    configuration: TerminalConfiguration.default
      .fontSize(14).windowPaddingX(0).windowPaddingY(0)
      .custom("clipboard-read", "deny").custom("clipboard-write", "deny"))

  init(terminal: RemoteTerminal) {
    self.terminal = terminal
    super.init(frame: .zero)
    drawsBackground = true
    backgroundColor = NSColor(Color(controller.backgroundColor))
    hasHorizontalScroller = true
    hasVerticalScroller = true
    autohidesScrollers = true
    terminal.display = { [weak self] in self?.render($0) }
    terminal.synchronize = { [weak self] in try await self?.synchronizeOutput() }
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError() }

  override func viewDidMoveToWindow() {
    super.viewDidMoveToWindow()
    if !(window?.firstResponder is NSTextView) { focus() }
  }

  override func layout() {
    super.layout()
    // Honor another Agent viewer's grid until this window is resized.
    if let sharedGridFrame, frame.size != sharedGridFrame {
      self.sharedGridFrame = nil
      hostGrid = nil
    }
    fit()
  }

  override func performKeyEquivalent(with event: NSEvent) -> Bool {
    guard terminal?.agentName == nil, let window, let surface,
      window.firstResponder === surface, window.attachedSheet == nil,
      event.type == .keyDown, event.charactersIgnoringModifiers == "d",
      event.modifierFlags.intersection([.shift, .control, .option, .command]) == .command
    else { return super.performKeyEquivalent(with: event) }
    if !event.isARepeat, wantsControl, let terminal, let current = terminal.current {
      terminal.end(current)
    }
    return true
  }

  func focus() {
    guard let surface, wantsControl, snapshot == nil, window?.isKeyWindow == true else { return }
    window?.makeFirstResponder(surface)
  }

  // The surface reports cell pixels. The independent IO callback only
  // confirms the grid once Ghostty has reflowed the remote screen.
  func terminalDidResize(_ size: TerminalGridMetrics) {
    metrics = size
    if hostGrid != nil { needsLayout = true }
  }

  private func fit() {
    guard let surface, contentSize.width > 0, contentSize.height > 0 else { return }
    var size = contentSize
    if let hostGrid, let metrics, metrics.cellWidthPixels > 0, metrics.cellHeightPixels > 0 {
      // Watchers must preserve cursor addressing at the controller's exact grid.
      let scale = window?.backingScaleFactor ?? 1
      size = CGSize(
        width: (CGFloat(hostGrid.columns) * CGFloat(metrics.cellWidthPixels) + 0.5) / scale,
        height: (CGFloat(hostGrid.rows) * CGFloat(metrics.cellHeightPixels) + 0.5) / scale)
    }
    if size != surface.frame.size { surface.setFrameSize(size) }
    if let viewport, hostGrid == nil, wantsControl {
      terminal?.resize(columns: Int(viewport.columns), rows: Int(viewport.rows))
    }
  }

  private func render(_ event: RemoteTerminal.Display) {
    switch event {
    case .snapshot(let grid, let data):
      clear()
      hostGrid = grid
      snapshot = data
      mount()
    case .size(let grid):
      if wantsControl { sharedGridFrame = frame.size }
      hostGrid = grid
      fit()
    case .control(let enabled):
      wantsControl = enabled
      if !enabled {
        permission.withLock { $0 = nil }
        if let surface, window?.firstResponder === surface { window?.makeFirstResponder(nil) }
      } else if snapshot == nil {
        enableInput()
      }
    case .output(let data): backend?.receive(data)
    case .clear: clear()
    }
  }

  private func clear() {
    generation = UUID()
    permission.withLock { $0 = nil }
    wantsControl = false
    snapshot = nil
    hostGrid = nil
    sharedGridFrame = nil
    viewport = nil
    metrics = nil
    surface?.delegate = nil
    surface?.controller = nil
    documentView = nil
    surface = nil
    backend?.discardPendingOutput()
    backend = nil
  }

  private func mount() {
    let access = OSAllocatedUnfairLock<UUID?>(initialState: nil)
    permission = access
    let mounted = generation
    let renderer = InMemoryTerminalSession(
      write: { [weak self] data in
        // Stamp input on Ghostty's IO thread, before crossing to the main actor.
        guard let token = access.withLock({ $0 }) else { return }
        DispatchQueue.main.async { [weak self] in
          guard let self, self.permission.withLock({ $0 }) == token else { return }
          self.terminal?.input(data)
        }
      },
      resize: { [weak self] size in
        DispatchQueue.main.async { [weak self] in
          guard let self, self.generation == mounted else { return }
          self.viewport = size
          self.fit()
        }
      })
    backend = renderer
    let view = AppTerminalView(frame: contentView.bounds)
    view.delegate = self
    view.acceptsFileDrops = false
    view.configuration = TerminalSurfaceOptions(backend: .inMemory(renderer))
    view.controller = controller
    view.setAccessibilityLabel("Remote terminal")
    surface = view
    documentView = view
    fit()
  }

  private func enableInput() {
    hostGrid = nil
    permission.withLock { $0 = UUID() }
    fit()
    if !(window?.firstResponder is NSTextView) { focus() }
  }

  private func synchronizeOutput() async throws {
    guard let backend else { return }
    let deadline = ContinuousClock.now + .seconds(10)
    while let hostGrid,
      Int(viewport?.columns ?? 0) != hostGrid.columns
        || Int(viewport?.rows ?? 0) != hostGrid.rows
    {
      guard ContinuousClock.now < deadline else { throw ComputerFailure.disconnected }
      try await Task.sleep(for: .milliseconds(8))
    }
    try Task.checkCancellation()
    if let snapshot {
      self.snapshot = nil
      backend.receiveReplay(snapshot)
      guard backend.waitForPendingOutput() else { throw ComputerFailure.disconnected }
      if wantsControl { enableInput() }
    }
    while backend.pendingOutputByteCount > 524_288 {
      try await Task.sleep(for: .milliseconds(8))
    }
  }
}

struct TerminalCanvas: NSViewRepresentable {
  let console: TerminalConsole
  func makeNSView(context: Context) -> TerminalConsole { console }
  func updateNSView(_ nsView: TerminalConsole, context: Context) {}
}
