import AppKit
import OkouCore
import SwiftUI

// A focused desktop with remote shortcuts owns Escape even in full screen.
final class DesktopWindow: NSWindow {
  override func sendEvent(_ event: NSEvent) {
    let surface = firstResponder as? RemoteSurface
    if let surface, [.leftMouseDown, .rightMouseDown, .otherMouseDown].contains(event.type),
      !surface.bounds.contains(surface.convert(event.locationInWindow, from: nil))
    {
      surface.suspend()
    }
    if styleMask.contains(.fullScreen), attachedSheet == nil, event.type == .keyDown,
      surface?.forwardsShortcuts != true,
      event.keyCode == 53,
      event.modifierFlags.intersection([.command, .control, .option, .shift]).isEmpty
    {
      if !event.isARepeat { toggleFullScreen(nil) }
      return
    }
    super.sendEvent(event)
  }
}

@MainActor
final class DesktopWindowController: NSObject, NSWindowDelegate, NSToolbarDelegate {
  private static let wordmarkItem = NSToolbarItem.Identifier("okou.wordmark")
  private static let modeSwitchItem = NSToolbarItem.Identifier("okou.modeSwitch")
  private var wordmarkView: NSImageView?
  private var modeSwitchControl: NSSegmentedControl?
  private var modeSwitchModes: [WindowMode] = []
  private static let welcomeSize = NSSize(width: 492, height: 438)
  private static let compactSize = NSSize(width: 640, height: 700)
  private var expandedSize = NSSize(width: 1024, height: 700)
  private let model: DesktopModel
  private let window: DesktopWindow

  init(model: DesktopModel) {
    self.model = model
    window = DesktopWindow(
      contentRect: NSRect(origin: .zero, size: Self.welcomeSize),
      styleMask: [.titled, .closable, .miniaturizable, .fullSizeContentView],
      backing: .buffered,
      defer: false)
    super.init()
    window.title = Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String ?? "Okou"
    window.titleVisibility = .hidden
    window.toolbarStyle = .unifiedCompact
    window.titlebarAppearsTransparent = true
    let toolbar = NSToolbar(identifier: "okou.main")
    toolbar.delegate = self
    toolbar.displayMode = .iconOnly
    toolbar.centeredItemIdentifiers = [Self.modeSwitchItem]
    window.toolbar = toolbar
    toolbar.isVisible = !model.showsWelcome
    window.isReleasedWhenClosed = false
    window.isMovableByWindowBackground = true
    window.collectionBehavior = [.fullScreenNone]
    window.delegate = self
    model.computers.window = window
    let hostingView = NSHostingView(rootView: DesktopView(model: model))
    // Prevent SwiftUI intrinsic content size from expanding NSWindow beyond screen/Metal limits.
    hostingView.sizingOptions = []
    // Keep AppKit in charge of the window limits when the hosting view changes tabs.
    let contentView = window.contentView!
    hostingView.frame = contentView.bounds
    hostingView.autoresizingMask = [.width, .height]
    contentView.addSubview(hostingView)
    window.titlebarSeparatorStyle = .none
    fitWindow(model.showsWelcome ? Self.welcomeSize : Self.compactSize, relativeTo: window.frame)
    window.center()
  }

  var isVisible: Bool { window.isVisible }

  func show() {
    window.makeKeyAndOrderFront(nil)
    NSApplication.shared.activate(ignoringOtherApps: true)
  }

  func hide() { window.orderOut(nil) }

  func windowShouldClose(_ sender: NSWindow) -> Bool {
    model.computers.disconnect()
    if model.chatIdentity != nil {
      model.setWindowMode(.status)
      model.chatPane = .opening
    }
    sender.orderOut(nil)
    return false
  }

  func toolbarDefaultItemIdentifiers(_ toolbar: NSToolbar) -> [NSToolbarItem.Identifier] {
    [Self.wordmarkItem, .flexibleSpace]
  }
  func toolbarAllowedItemIdentifiers(_ toolbar: NSToolbar) -> [NSToolbarItem.Identifier] {
    [Self.wordmarkItem, Self.modeSwitchItem, .flexibleSpace]
  }
  func toolbar(
    _ toolbar: NSToolbar, itemForItemIdentifier itemIdentifier: NSToolbarItem.Identifier,
    willBeInsertedIntoToolbar flag: Bool
  ) -> NSToolbarItem? {
    if itemIdentifier == Self.modeSwitchItem {
      let item = NSToolbarItem(itemIdentifier: itemIdentifier)
      item.label = "View"
      item.view = makeModeSwitch()
      return item
    }
    guard itemIdentifier == Self.wordmarkItem,
      let url = Bundle.main.url(forResource: "wordmark", withExtension: "png"),
      let image = NSImage(contentsOf: url)
    else { return nil }
    let container = NSView(frame: NSRect(x: 0, y: 0, width: 64, height: 22))
    container.translatesAutoresizingMaskIntoConstraints = false
    NSLayoutConstraint.activate([
      container.widthAnchor.constraint(equalToConstant: 64),
      container.heightAnchor.constraint(equalToConstant: 22),
    ])
    let view = NSImageView(frame: container.bounds)
    image.isTemplate = true
    view.contentTintColor = .labelColor
    view.image = image
    view.imageScaling = .scaleProportionallyUpOrDown
    view.setAccessibilityElement(false)
    container.addSubview(view)
    wordmarkView = view
    let item = NSToolbarItem(itemIdentifier: itemIdentifier)
    item.label = "Okou"
    item.view = container
    // Keep the decorative wordmark off the toolbar's automatic Liquid Glass background.
    item.isBordered = false
    return item
  }
  private func syncWindowSize(toolbar: NSToolbar, expanded: Bool) {
    let welcome = model.showsWelcome
    let wasExpanded = window.styleMask.contains(.resizable)
    guard !model.computers.fullScreen, wasExpanded != expanded || toolbar.isVisible == welcome else {
      return
    }

    let previous = window.frame
    toolbar.isVisible = !welcome
    if expanded {
      window.styleMask.insert(.resizable)
      window.contentMinSize = NSSize(width: 840, height: 580)
    } else if wasExpanded {
      expandedSize = previous.size
      window.contentMinSize = .zero
      window.styleMask.remove(.resizable)
    }

    let compact = welcome ? Self.welcomeSize : Self.compactSize
    fitWindow(expanded ? expandedSize : compact, relativeTo: previous)
  }
  // Keep the centered tab control under the pointer unless the screen edge intervenes.
  private func fitWindow(_ requested: NSSize, relativeTo previous: NSRect) {
    var size = requested
    let visible = (window.screen ?? NSScreen.main)?.visibleFrame
    if let visible {
      size.width = min(size.width, visible.width)
      size.height = min(size.height, visible.height)
    }
    var origin = NSPoint(
      x: (previous.midX - size.width / 2).rounded(), y: previous.maxY - size.height)
    if let visible {
      origin.x = min(max(origin.x, visible.minX), visible.maxX - size.width)
      origin.y = min(max(origin.y, visible.minY), visible.maxY - size.height)
    }
    let frame = NSRect(origin: origin, size: size)
    if frame != window.frame { window.setFrame(frame, display: window.isVisible) }
  }
  private func makeModeSwitch() -> NSSegmentedControl {
    modeSwitchModes = model.windowModes
    let control = NSSegmentedControl(
      labels: modeSwitchModes.map(\.rawValue), trackingMode: .selectOne,
      target: self, action: #selector(modeSwitchChanged(_:)))
    control.segmentStyle = .automatic
    for (index, mode) in modeSwitchModes.enumerated() {
      control.setWidth(mode == .computers ? 96 : 72, forSegment: index)
    }
    modeSwitchControl = control
    return control
  }
  func syncToolbarModeSwitch() {
    guard let toolbar = window.toolbar else { return }
    let shouldShow = model.canShow(.status)
    syncWindowSize(toolbar: toolbar, expanded: (shouldShow && model.windowMode == .computers)
      || (model.windowMode == .logs && model.canShow(.logs)))
    let existingIndex = toolbar.items.firstIndex { $0.itemIdentifier == Self.modeSwitchItem }
    if shouldShow {
      if let existingIndex {
        if modeSwitchModes != model.windowModes {
          toolbar.items[existingIndex].view = makeModeSwitch()
        }
      } else {
        toolbar.insertItem(withItemIdentifier: Self.modeSwitchItem, at: toolbar.items.count)
        toolbar.insertItem(withItemIdentifier: .flexibleSpace, at: toolbar.items.count)
      }
      guard let control = modeSwitchControl else { return }
      for (index, mode) in modeSwitchModes.enumerated() {
        control.setEnabled(model.canShow(mode), forSegment: index)
      }
      if let index = modeSwitchModes.firstIndex(of: model.windowMode),
        control.selectedSegment != index
      {
        control.selectedSegment = index
      }
    } else if let existingIndex {
      toolbar.removeItem(at: existingIndex)
      if existingIndex < toolbar.items.count,
        toolbar.items[existingIndex].itemIdentifier == .flexibleSpace
      {
        toolbar.removeItem(at: existingIndex)
      }
      modeSwitchControl = nil
    }
  }
  @objc private func modeSwitchChanged(_ sender: NSSegmentedControl) {
    guard sender === modeSwitchControl, modeSwitchModes.indices.contains(sender.selectedSegment)
    else { return }
    model.setWindowMode(modeSwitchModes[sender.selectedSegment])
  }

  func windowDidBecomeKey(_ notification: Notification) {
    guard let viewer = model.computers.viewer, !(window.firstResponder is NSTextView) else {
      return
    }
    viewer.console?.focus()
  }

  func windowDidResignKey(_ notification: Notification) {
    model.computers.viewer?.surface?.suspend()
  }

  func windowWillEnterFullScreen(_ notification: Notification) {
    model.computers.fullScreen = true
  }

  func windowDidEnterFullScreen(_ notification: Notification) {
    guard let viewer = model.computers.viewer else {
      window.toggleFullScreen(nil)
      return
    }
    if viewer.input?.controlling == true { viewer.surface?.focus() }
  }

  func window(
    _ window: NSWindow,
    willUseFullScreenPresentationOptions proposedOptions: NSApplication.PresentationOptions
  ) -> NSApplication.PresentationOptions {
    proposedOptions.union([.autoHideToolbar])
  }

  func windowDidExitFullScreen(_ notification: Notification) { restoreWindow() }
  func windowDidFailToEnterFullScreen(_ window: NSWindow) { restoreWindow() }

  private func restoreWindow() {
    model.computers.fullScreen = false
    if model.computers.viewer == nil { window.collectionBehavior = [.fullScreenNone] }
    syncToolbarModeSwitch()
  }

  func windowDidChangeOcclusionState(_ notification: Notification) {
    model.computers.visible = window.occlusionState.contains(.visible)
  }
  func windowDidUpdate(_ notification: Notification) {
    guard window.toolbar?.isVisible == true, let contentView = window.contentView else { return }
    let top = contentView.convert(contentView.bounds, to: nil).maxY
    // Center within the native toolbar and its matching SwiftUI extension together.
    let titlebarHeight = top - window.contentLayoutRect.maxY + DesktopView.titlebarExtension
    let center = NSPoint(x: 0, y: top - titlebarHeight / 2)
    let views: [NSView?] = [
      window.standardWindowButton(.closeButton),
      window.standardWindowButton(.miniaturizeButton),
      window.standardWindowButton(.zoomButton),
      wordmarkView,
    ]
    for case let view? in views {
      guard let superview = view.superview else { continue }
      let originY = superview.convert(center, from: nil).y - view.frame.height / 2
      if view.frame.origin.y != originY {
        view.setFrameOrigin(NSPoint(x: view.frame.origin.x, y: originY))
      }
    }
  }
}
