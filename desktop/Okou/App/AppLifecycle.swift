import AppKit
import ClerkKit
import OkouCore
import Sparkle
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
final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate, NSToolbarDelegate,
  SPUUpdaterDelegate
{
  private static let wordmarkItem = NSToolbarItem.Identifier("okou.wordmark")
  private static let modeSwitchItem = NSToolbarItem.Identifier("okou.modeSwitch")
  private static let backgroundUpdateVersionKey = "desktopBackgroundUpdateRelaunchVersion"
  private var wordmarkView: NSImageView?
  private var modeSwitchControl: NSSegmentedControl?
  private var modeSwitchModes: [WindowMode] = []
  private static let welcomeSize = NSSize(width: 492, height: 438)
  private static let compactSize = NSSize(width: 640, height: 700)
  private var expandedSize = NSSize(width: 1024, height: 700)
  private var window: NSWindow!
  private var model: DesktopModel!
  private var chatOwner: DesktopSessionIdentity?
  private var switchingChatWorkspace = false
  private var chromeSetup: ChromeSetupPanel?
  private let chatViewer = ChatViewerWindow()
  private var statusItem: NSStatusItem!
  private var defaultTrayImage: NSImage?
  private var orangeTrayImage: NSImage?
  private var updater: SPUUpdater?
  private var updateDriver: DesktopUpdateDriver?
  private var updateProbe = DesktopUpdateProbe()
  private var probeTimer: Task<Void, Never>?
  private var requiredCheckPending = false
  private var terminating = false
  private var menuRefreshPending = false
  private var installedStatusMenu: StatusMenuState?
  private var lockDescriptor: Int32 = -1
  private lazy var checkForUpdatesItem = item(
    "Check for Updates...", action: #selector(checkForUpdates), enabled: false)
  private lazy var settingsItem = item("Settings…", action: #selector(showSettings), key: ",")
  private lazy var viewItems = WindowMode.allCases.map { mode in
    let action: Selector = switch mode {
    case .status: #selector(showStatus)
    case .computers: #selector(showComputers)
    case .logs: #selector(showLogs)
    case .settings: #selector(showSettings)
    }
    return (mode, item(mode.rawValue, action: action))
  }
  private lazy var mainMenu = makeMainMenu()

  func applicationDidFinishLaunching(_ notification: Notification) {
    // GUI apps inherit a 256-FD soft limit on macOS; raise it early so multiple
    // tunnel sessions and network connections do not hit EMFILE.
    _ = NodeProcessManager.raiseOpenFileLimit()
    let diagnosticRun =
      CommandLine.arguments.contains("--smoke-test")
      || CommandLine.arguments.contains("--auth-smoke-test")
    let readOnlyVolume = DesktopInstallLocation.isOnReadOnlyVolume(Bundle.main.bundleURL)
    if !diagnosticRun {
      let identifier = Bundle.main.bundleIdentifier!
      DesktopTelemetry.start(
        dsn: Bundle.main.object(forInfoDictionaryKey: "OkouSentryDSN") as? String,
        version: Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String,
        environment: identifier == "ai.okou.desktop" ? "production" : "development",
        cacheDirectory: FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
          .appendingPathComponent(identifier).appendingPathComponent("sentry-desktop-main"),
        tags: ["readOnlyVolume": String(readOnlyVolume)], appActive: NSApp.isActive)
    }
    var phase = DesktopStartupPhase.configuration
    do {
      let configuration = try DesktopConfiguration.load()
      if CommandLine.arguments.contains("--smoke-test") {
        try smokeTest(configuration: configuration)
        NSApplication.shared.terminate(nil)
        return
      }
      let profile = try configuration.profile()
      if CommandLine.arguments.contains("--auth-smoke-test") {
        DesktopModel.configureAuthentication(configuration, profile: profile)
        let proof: JSONValue = .object([
          "keychainService": .string(profile.keychainService),
          "signedIn": .bool(Clerk.shared.session != nil),
        ])
        print(proof.formatted)
        NSApplication.shared.terminate(nil)
        return
      }
      phase = .profile
      let desktopModel = try DesktopModel(configuration: configuration, profile: profile)
      phase = .instanceLock
      lockDescriptor = try DesktopInstanceLock.acquire(
        at: profile.directory.appendingPathComponent("native-desktop.lock"))
      // Assign the model only after this launch owns the profile, so quitting to relaunch
      // from Applications terminates immediately instead of draining a host it never started.
      if readOnlyVolume, relaunchFromApplications(runningVersion: desktopModel.version) { return }
      model = desktopModel
      window = DesktopWindow(
        contentRect: NSRect(origin: .zero, size: Self.welcomeSize),
        styleMask: [.titled, .closable, .miniaturizable, .fullSizeContentView],
        backing: .buffered,
        defer: false)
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
      // Show the running instance in the Dock even after a background update.
      NSApplication.shared.setActivationPolicy(.regular)
      // Older releases leave this one-shot flag when replacing the app in the background.
      let backgroundUpdateVersion = UserDefaults.standard.string(
        forKey: Self.backgroundUpdateVersionKey)
      UserDefaults.standard.removeObject(forKey: Self.backgroundUpdateVersionKey)
      if backgroundUpdateVersion != model.version { showWindow() }
      statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
      if let url = Bundle.main.url(forResource: "trayTemplate", withExtension: "png"),
        let image = NSImage(contentsOf: url)
      {
        image.isTemplate = true
        image.size = NSSize(width: 18, height: 18)
        defaultTrayImage = image
        orangeTrayImage = Self.tintedTrayImage(
          from: image, color: NSColor(srgbRed: 1, green: 0.647, blue: 0, alpha: 1))
      } else {
        defaultTrayImage = NSImage(
          systemSymbolName: "circle.dotted", accessibilityDescription: "Okou")
      }
      updateStatusItem()
      model.didChange = { [weak self] in
        self?.scheduleMenus()
      }
      // Unsigned CI artifacts exercise startup without attempting a
      // production update; distribution artifacts use Developer ID trust.
      if Bundle.main.object(forInfoDictionaryKey: "OkouUpdatesEnabled") as? Bool == true {
        let driver = DesktopUpdateDriver(model: model)
        updateDriver = driver
        let updater = SPUUpdater(
          hostBundle: .main, applicationBundle: .main,
          userDriver: driver, delegate: self)
        self.updater = updater
        phase = .updater
        // A saved Sparkle preference takes precedence over the bundle default.
        updater.automaticallyChecksForUpdates = false
        try updater.start()
        model.requestRemoteUpdate = { [weak self] in
          guard let self, !terminating, !model.compatibility.required,
            let updater = self.updater, let driver = updateDriver
          else { return }
          if let owner = model.lastSessionIdentity, updateProbe.deferIfProbing(.remote(owner)) {
            return
          }
          guard updater.canCheckForUpdates else { return }
          driver.beginRemoteUpdate()
          updater.checkForUpdates()
        }
      }
      // Clerk presents a sheet, including for grants initiated from the menu bar.
      model.showChat = { [weak self] in self?.showWindow() }
      model.showAccessWindow = { [weak self] in
        guard let self else { return }
        if model.chatIdentity != nil { showNativeSettings() } else { showNativeWindow() }
      }
      model.requestRequiredUpdate = { [weak self] in
        self?.showNativeWindow()
        self?.checkRequiredUpdate()
      }
      model.checkForUpdates = { [weak self] in self?.checkForUpdates() }
      scheduleMenus()
      model.start()
      NSWorkspace.shared.notificationCenter.addObserver(
        self, selector: #selector(workspaceDidWake), name: NSWorkspace.didWakeNotification,
        object: nil)
    } catch {
      // Diagnostic runs return before taking the profile lock.
      if (error as? DesktopFailure)?.code == "already_running",
        case let (other, otherURL)? = otherRunningCopy()
      {
        handleRunningCopy(other, at: otherURL, readOnlyVolume: readOnlyVolume)
        return
      }
      if !diagnosticRun { DesktopTelemetry.captureStartupFailure(error, phase: phase) }
      let alert = NSAlert()
      alert.messageText = "Unable to start Okou"
      alert.informativeText = error.localizedDescription
      alert.runModal()
      if !diagnosticRun { DesktopTelemetry.close() }
      NSApplication.shared.terminate(nil)
    }
  }
  /// Another live Okou process for the same profile, which holds the startup lock.
  private func otherRunningCopy() -> (NSRunningApplication, URL)? {
    guard let identifier = Bundle.main.bundleIdentifier else { return nil }
    let current = ProcessInfo.processInfo.processIdentifier
    return NSRunningApplication.runningApplications(withBundleIdentifier: identifier)
      .lazy.compactMap { application -> (NSRunningApplication, URL)? in
        guard application.processIdentifier != current, !application.isTerminated,
          let url = application.bundleURL
        else { return nil }
        return (application, url)
      }.first
  }
  /// Offers to replace the copy that holds the startup lock with this one, or switches to it.
  /// A copy launched from a read-only volume always switches to a copy that can update itself.
  private func handleRunningCopy(
    _ other: NSRunningApplication, at otherURL: URL, readOnlyVolume: Bool
  ) {
    let otherReadOnly = DesktopInstallLocation.isOnReadOnlyVolume(otherURL)
    let otherVersion =
      Bundle(url: otherURL)?.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String
    DesktopTelemetry.captureStartupFoundRunningCopy(
      otherCopyVersion: otherVersion, otherCopyReadOnlyVolume: otherReadOnly)
    var replace = false
    if !readOnlyVolume || otherReadOnly {
      let name = otherVersion.map { "Okou \($0)" } ?? "Another copy of Okou"
      let location =
        otherReadOnly
        ? "from a read-only location, such as its disk image, so it can't install updates"
        : "from another location"
      let alert = NSAlert()
      alert.messageText = "Okou is already open"
      alert.informativeText = "\(name) is running \(location). Quit it and use this copy instead?"
      alert.addButton(withTitle: "Quit Other Copy")
      alert.addButton(withTitle: "Keep Other Copy")
      NSApplication.shared.activate()
      replace = alert.runModal() == .alertFirstButtonReturn
    }
    DesktopTelemetry.close()
    guard replace else {
      // Opening the running copy's bundle reopens it and shows its window. This launch quits
      // once Launch Services has handled the request, whether or not it succeeded.
      NSWorkspace.shared.openApplication(
        at: otherURL, configuration: NSWorkspace.OpenConfiguration()
      ) { @Sendable _, _ in
        Task { @MainActor in NSApplication.shared.terminate(nil) }
      }
      return
    }
    // The other copy asks for confirmation itself while a command is running.
    other.terminate()
    do {
      try DesktopRelaunch.open(
        Bundle.main.bundleURL,
        afterExitOf: [other.processIdentifier, ProcessInfo.processInfo.processIdentifier],
        timeout: .seconds(120))
    } catch {
      let alert = NSAlert()
      alert.messageText = "Open Okou again"
      alert.informativeText = "After the other copy of Okou quits, open Okou again."
      alert.runModal()
    }
    NSApplication.shared.terminate(nil)
  }
  /// A copy on a read-only volume, such as its disk image, cannot install updates. Offers to
  /// move it into Applications, or to open a copy already there that is at least as new, and
  /// returns true when this launch quits so that copy can start.
  private func relaunchFromApplications(runningVersion: String) -> Bool {
    let source = Bundle.main.bundleURL
    let destination = FileManager.default.urls(for: .applicationDirectory, in: .localDomainMask)[0]
      .appendingPathComponent(source.lastPathComponent)
    let installedVersion =
      Bundle(url: destination)?.object(forInfoDictionaryKey: "CFBundleShortVersionString")
      as? String
    let plan = DesktopInstallLocation.plan(
      runningVersion: runningVersion, installedVersion: installedVersion)
    let alert = NSAlert()
    switch plan {
    case .install:
      alert.messageText = String(localized: "Move Okou to Applications?")
      alert.informativeText = String(localized: "This lets Okou stay up to date automatically.")
      alert.addButton(withTitle: String(localized: "Move and Open"))
    case .openInstalled:
      alert.messageText = String(localized: "Okou is already installed.")
      alert.informativeText = String(localized: "Open Okou from Applications to keep it up to date.")
      alert.addButton(withTitle: String(localized: "Open from Applications"))
    }
    alert.addButton(withTitle: String(localized: "Not Now"))
    NSApplication.shared.activate()
    guard alert.runModal() == .alertFirstButtonReturn else { return false }
    do {
      if plan == .install { try DesktopInstallLocation.install(source, at: destination) }
      try DesktopRelaunch.open(
        destination, afterExitOf: [ProcessInfo.processInfo.processIdentifier],
        timeout: .seconds(30))
    } catch {
      let failure = NSAlert()
      failure.messageText = String(localized: "Unable to move Okou")
      failure.informativeText =
        String(localized: "Drag Okou to Applications, then open it from there.")
      failure.runModal()
      return false
    }
    DesktopTelemetry.close()
    NSApplication.shared.terminate(nil)
    return true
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
  private func syncToolbarModeSwitch() {
    guard let toolbar = window?.toolbar, model != nil else { return }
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
  func windowDidBecomeKey(_ notification: Notification) {
    guard let viewer = model?.computers.viewer, !(window.firstResponder is NSTextView) else {
      return
    }
    viewer.console?.focus()
  }

  func windowDidResignKey(_ notification: Notification) {
    model?.computers.viewer?.surface?.suspend()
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
    guard let window, model != nil else { return }
    model.computers.visible = window.occlusionState.contains(.visible)
  }
  func windowDidUpdate(_ notification: Notification) {
    guard window?.toolbar?.isVisible == true, let contentView = window.contentView else { return }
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
  private func smokeTest(configuration: DesktopConfiguration) throws {
    guard Bundle.main.bundleIdentifier != nil, configuration.product == "okou",
      FileManager.default.isExecutableFile(atPath: DesktopModel.agentDesktopURL.path),
      FileManager.default.isExecutableFile(atPath: DesktopModel.agentDesktopHelperURL.path)
    else {
      throw DesktopFailure("invalid_package", "Native app package is incomplete")
    }
    try DesktopChat.smokeTest()
    let proof: JSONValue = .object([
      "bundleId": .string(Bundle.main.bundleIdentifier!), "native": .bool(true),
      "version": .string(
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as! String),
      "capabilities": .strings(NodeProcessManager.capabilities),
    ])
    print(proof.formatted)
  }
  private func showNativeWindow() {
    window?.makeKeyAndOrderFront(nil)
    NSApplication.shared.activate(ignoringOtherApps: true)
  }
  func applicationDidResignActive(_ notification: Notification) {
    DesktopTelemetry.hangs?.setActive(false)
  }
  func applicationDidBecomeActive(_ notification: Notification) {
    DesktopTelemetry.hangs?.setActive(true)
    guard model != nil, !terminating else { return }
    model.chat.nativeDidActivate()
    Task {
      await model.refreshPermissions()
      await model.checkCompatibility()
      await model.synchronizeSession()
    }
  }
  @objc private func workspaceDidWake(_ notification: Notification) {
    DesktopTelemetry.hangs?.didWake()
    guard model != nil, !terminating else { return }
    scheduleUpdateProbe()
    Task { await model.synchronizeSession() }
  }
  private func scheduleUpdateProbe() {
    probeTimer?.cancel()
    probeTimer = nil
    // An active Sparkle session reschedules from its completion callback.
    guard !terminating, model.chatIdentity != nil, !model.compatibility.required,
      let updater, !updater.sessionInProgress
    else { return }
    if updateProbe.beginIfDue() {
      updater.checkForUpdateInformation()
    } else if let deadline = updateProbe.nextCheck {
      probeTimer = Task { [weak self] in
        do { try await Task.sleep(until: deadline, clock: .continuous) } catch { return }
        self?.scheduleUpdateProbe()
      }
    }
  }
  private func checkRequiredUpdate() {
    guard let updater else {
      model.upgradePhase = .failed(
        "Automatic updates are unavailable in this build. Download the latest Okou.")
      return
    }
    updateDriver?.requireUpgrade()
    if updater.canCheckForUpdates {
      requiredCheckPending = false
      updater.checkForUpdates()
    } else {
      // A local or remote check may already own Sparkle.
      requiredCheckPending = true
    }
  }

  func application(_ application: NSApplication, open urls: [URL]) {
    guard !terminating, let model, let owner = chatOwner, model.chatIdentity == owner,
      let identifier = Bundle.main.bundleIdentifier
    else { return }
    for url in urls {
      if let result = DesktopConnectorReturn(url, bundleIdentifier: identifier) {
        model.chat.resumeConnector(result)
      }
    }
  }

  func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool
  {
    showWindow()
    return false
  }
  func windowShouldClose(_ sender: NSWindow) -> Bool {
    model?.computers.disconnect()
    if model?.chatIdentity != nil {
      model.setWindowMode(.status)
      model.chatPane = .opening
    }
    sender.orderOut(nil)
    return false
  }
  func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }
  func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
    guard model != nil else { return .terminateNow }
    guard !terminating else { return .terminateLater }
    terminating = true
    probeTimer?.cancel()
    chatViewer.reset()
    Task {
      await model.shutdown()
      DesktopTelemetry.close()
      NSApplication.shared.reply(toApplicationShouldTerminate: true)
    }
    return .terminateLater
  }
  func applicationWillTerminate(_ notification: Notification) {
    if lockDescriptor >= 0 { close(lockDescriptor) }
  }
  private func scheduleMenus() {
    guard !menuRefreshPending else { return }
    menuRefreshPending = true
    DispatchQueue.main.async { [weak self] in
      guard let self else { return }
      self.menuRefreshPending = false
      self.installMenus()
    }
  }
  private func item(
    _ title: String, action: Selector? = nil, key: String = "", enabled: Bool = true
  ) -> NSMenuItem {
    let item = NSMenuItem(title: title, action: action, keyEquivalent: key)
    item.target = self
    item.isEnabled = enabled
    return item
  }
  private static func tintedTrayImage(from template: NSImage, color: NSColor) -> NSImage {
    let pointSize = NSSize(width: 18, height: 18)
    let pixelSize = 36
    guard
      let rep = NSBitmapImageRep(
        bitmapDataPlanes: nil,
        pixelsWide: pixelSize,
        pixelsHigh: pixelSize,
        bitsPerSample: 8,
        samplesPerPixel: 4,
        hasAlpha: true,
        isPlanar: false,
        colorSpaceName: .deviceRGB,
        bytesPerRow: 0,
        bitsPerPixel: 0)
    else { return template }
    rep.size = pointSize
    NSGraphicsContext.saveGraphicsState()
    if let context = NSGraphicsContext(bitmapImageRep: rep) {
      NSGraphicsContext.current = context
      let rect = NSRect(origin: .zero, size: pointSize)
      template.draw(in: rect)
      color.setFill()
      rect.fill(using: .sourceAtop)
    }
    NSGraphicsContext.restoreGraphicsState()
    let image = NSImage(size: pointSize)
    image.addRepresentation(rep)
    image.isTemplate = false
    return image
  }
  private func updateStatusButton(phase: RemoteDeviceAccessPhase, accessTitle: String?) {
    guard let button = statusItem?.button else { return }
    button.toolTip = accessTitle.map { "Okou · \($0)" } ?? "Okou"
    switch phase {
    case .off:
      button.image = defaultTrayImage
      button.imagePosition = .imageOnly
      button.attributedTitle = NSAttributedString(string: "")
    case .always:
      button.image = orangeTrayImage ?? defaultTrayImage
      button.imagePosition = .imageOnly
      button.attributedTitle = NSAttributedString(string: "")
    case .timed(_, _, let label):
      button.image = orangeTrayImage ?? defaultTrayImage
      button.imagePosition = .imageLeading
      button.attributedTitle = NSAttributedString(
        string: " \(label)",
        attributes: [.font: NSFont.monospacedDigitSystemFont(ofSize: 12.5, weight: .medium)])
    }
  }
  private func installMenus() {
    guard model != nil else { return }
    updateStatusItem()
    syncToolbarModeSwitch()
    updateMainMenu()
    syncChat()
  }
  private struct StatusMenuState: Equatable {
    let status: String
    let accessTitle: String?
    let options: [ServiceAccessOption]
    let accessOpen: Bool
    let canChangeAccess: Bool
    let ready: Bool
    let signInEnabled: Bool?
    let online: Bool
    let canToggleOnline: Bool
  }
  private func updateStatusItem() {
    guard let statusItem else { return }
    let access = model.accessState
    let presentation = access?.presentation(at: Date())
    let phase = presentation?.phase ?? .off
    let accessTitle = presentation?.menuItemTitle
    updateStatusButton(phase: phase, accessTitle: accessTitle)

    let online = model.online
    let ready = model.ready
    let available = access.flatMap { $0.services.isEmpty ? nil : $0 }
    let status = online ? model.statusLabel : ready ? "Offline" : "Needs setup"
    let state = StatusMenuState(
      status: model.compatibility.required ? "Update required" : status,
      accessTitle: available == nil ? nil : accessTitle,
      options: available?.serviceOptions ?? [],
      accessOpen: phase.isOpen,
      canChangeAccess: available != nil && !model.accessUpdating,
      ready: ready || model.chatIdentity != nil,
      signInEnabled: model.destination == .signIn && !model.compatibility.required ? !model.busy : nil,
      online: online,
      canToggleOnline: !model.busy && ready)
    guard state != installedStatusMenu else { return }
    installedStatusMenu = state
    statusItem.menu = makeStatusMenu(state)
  }
  // Menu bar and legacy chat clients use AppKit. Chat never sends a grant over the pipe.
  private func accessMenu(_ options: [ServiceAccessOption], open: Bool, enabled: Bool) -> NSMenu {
    let choices = NSMenu()
    choices.autoenablesItems = false
    for option in options {
      let choice = item(option.title(currentlyOpen: open), action: #selector(changePermission(_:)), enabled: enabled)
      choice.representedObject = option
      choices.addItem(choice)
    }
    return choices
  }
  private func makeStatusMenu(_ state: StatusMenuState) -> NSMenu {
    let menu = NSMenu()
    menu.autoenablesItems = false
    menu.addItem(item("Okou · \(state.status)", enabled: false))
    if let accessTitle = state.accessTitle {
      let entry = item(accessTitle)
      entry.submenu = accessMenu(state.options, open: state.accessOpen, enabled: state.canChangeAccess)
      menu.addItem(entry)
    }
    menu.addItem(.separator())
    menu.addItem(item("Open Okou", action: #selector(showWindow)))
    if state.ready {
      menu.addItem(item("Logs", action: #selector(showLogs)))
      menu.addItem(item("Settings…", action: #selector(showSettings)))
    }
    if let enabled = state.signInEnabled {
      menu.addItem(item("Sign in to Okou", action: #selector(signIn), enabled: enabled))
    }
    menu.addItem(.separator())
    menu.addItem(
      item(
        state.online ? "Go offline" : "Go online", action: #selector(toggleOnline),
        enabled: state.canToggleOnline))
    menu.addItem(item("Quit Okou", action: #selector(quit)))
    return menu
  }
  private func updateMainMenu() {
    let main = mainMenu
    let canCheckForUpdates = updateProbe.isProbing || updater?.canCheckForUpdates == true
    if checkForUpdatesItem.isEnabled != canCheckForUpdates {
      checkForUpdatesItem.isEnabled = canCheckForUpdates
    }
    if model.canCheckForUpdates != canCheckForUpdates {
      model.canCheckForUpdates = canCheckForUpdates
    }
    let visibleModes = model.windowModes
    for (mode, menuItem) in viewItems {
      mode.updateMenuItem(menuItem, in: visibleModes)
      let enabled = model.canShow(mode)
      if menuItem.isEnabled != enabled { menuItem.isEnabled = enabled }
      let state: NSControl.StateValue = model.windowMode == mode ? .on : .off
      if menuItem.state != state { menuItem.state = state }
    }
    let settingsEnabled = model.canShow(.settings)
    if settingsItem.isEnabled != settingsEnabled { settingsItem.isEnabled = settingsEnabled }
    // Replacing the main menu makes AppKit re-read input sources for its shortcuts.
    // Permission changes only need to update the existing menu items.
    if NSApplication.shared.mainMenu !== main {
      NSApplication.shared.mainMenu = main
    }
  }
  private func makeMainMenu() -> NSMenu {
    let main = NSMenu()
    let app = NSMenu()
    app.autoenablesItems = false
    app.addItem(item("About Okou", action: #selector(about)))
    app.addItem(checkForUpdatesItem)
    app.addItem(.separator())
    app.addItem(settingsItem)
    app.addItem(.separator())
    app.addItem(item("Quit Okou", action: #selector(quit), key: "q"))
    let application = NSMenuItem(title: "Okou", action: nil, keyEquivalent: "")
    application.submenu = app
    main.addItem(application)
    let edit = NSMenu(title: "Edit")
    for (title, selector, key) in [
      ("Undo", "undo:", "z"), ("Cut", "cut:", "x"), ("Copy", "copy:", "c"),
      ("Paste", "paste:", "v"), ("Select All", "selectAll:", "a"),
    ] {
      edit.addItem(
        NSMenuItem(title: title, action: NSSelectorFromString(selector), keyEquivalent: key))
    }
    let editing = NSMenuItem(title: "Edit", action: nil, keyEquivalent: "")
    editing.submenu = edit
    main.addItem(editing)
    let viewMenu = NSMenu(title: "View")
    viewMenu.autoenablesItems = false
    for (_, menuItem) in viewItems { viewMenu.addItem(menuItem) }
    let view = NSMenuItem(title: "View", action: nil, keyEquivalent: "")
    view.submenu = viewMenu
    main.addItem(view)
    let windowMenu = NSMenu(title: "Window")
    windowMenu.addItem(
      NSMenuItem(
        title: "Minimize", action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m"))
    windowMenu.addItem(
      NSMenuItem(title: "Close", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w"))
    let windows = NSMenuItem(title: "Window", action: nil, keyEquivalent: "")
    windows.submenu = windowMenu
    main.addItem(windows)
    return main
  }
  @objc private func signIn() {
    showWindow()
    model.signIn()
  }
  @objc private func toggleOnline() { model.online ? model.goOffline() : model.goOnline() }
  @objc private func changePermission(_ sender: NSMenuItem) {
    guard let change = sender.representedObject as? ServiceAccessOption else { return }
    model.setAccess(change)
  }

  @objc private func modeSwitchChanged(_ sender: NSSegmentedControl) {
    guard sender === modeSwitchControl, modeSwitchModes.indices.contains(sender.selectedSegment)
    else { return }
    model.setWindowMode(modeSwitchModes[sender.selectedSegment])
  }
  @objc private func showStatus() {
    model.setWindowMode(.status)
    showWindow()
  }
  @objc private func showComputers() {
    guard model.canShow(.computers) else { return }
    model.setWindowMode(.computers)
    showWindow()
  }
  @objc private func showLogs() {
    model.setWindowMode(.logs)
    showNativeWindow()
  }
  @objc private func showSettings() {
    if model.chatIdentity != nil, model.chatPane != .failure {
      openChatWindow(settings: true)
    } else {
      showNativeSettings()
    }
  }
  private func showNativeSettings() {
    model.setWindowMode(.settings)
    showNativeWindow()
  }
  @objc private func about() { NSApplication.shared.orderFrontStandardAboutPanel(nil) }
  @objc private func quit() { NSApplication.shared.terminate(nil) }
  @objc private func checkForUpdates() {
    guard !updateProbe.deferIfProbing(.local) else { return }
    updater?.checkForUpdates()
  }
  func updater(_ updater: SPUUpdater, didFindValidUpdate item: SUAppcastItem) {
    model.availableUpdateVersion =
      !item.isInformationOnlyUpdate && model.compatibility.permitsUpdate(item.versionString)
      ? item.versionString : nil
  }
  func updaterDidNotFindUpdate(_ updater: SPUUpdater) {
    model.availableUpdateVersion = nil
  }
  func updater(
    _ updater: SPUUpdater, shouldProceedWithUpdate item: SUAppcastItem,
    updateCheck: SPUUpdateCheck
  ) throws {
    if model.compatibility.required
      && (item.isInformationOnlyUpdate || !model.compatibility.permitsUpdate(item.versionString))
    {
      throw DesktopFailure(
        "unsupported_update", "No update meeting the minimum version is available")
    }
  }
  func updater(
    _ updater: SPUUpdater, didFinishUpdateCycleFor updateCheck: SPUUpdateCheck,
    error: Error?
  ) {
    if updateProbe.isProbing {
      let pending = updateProbe.finish(owner: model.lastSessionIdentity)
      if !terminating, !model.compatibility.required {
        switch pending {
        case .local: checkForUpdates()
        case .remote: model.requestRemoteUpdate?()
        case nil: break
        }
      }
    } else {
      updateDriver?.finishCycle(failed: error != nil)
      if let error, model.compatibility.required, !model.upgradePhase.failed {
        model.upgradePhase = .failed(DesktopUpdateDriver.failureMessage(error))
      }
    }
    if requiredCheckPending, model.compatibility.required {
      requiredCheckPending = false
      DispatchQueue.main.async { [weak self] in self?.checkRequiredUpdate() }
    }
    scheduleUpdateProbe()
    scheduleMenus()
  }
}

@main
struct OkouApplication {
  @MainActor static func main() {
    let application = NSApplication.shared
    let delegate = AppDelegate()
    application.delegate = delegate
    application.setActivationPolicy(.accessory)
    withExtendedLifetime(delegate) { application.run() }
  }
}

extension AppDelegate {
  // React once to a verified workspace transition. Background launches and
  // subsequent host or permission changes must not steal focus from the user.
  private func syncChat() {
    guard !terminating else { return }
    let owner = model.chatIdentity
    if chatOwner != owner {
      let wasChat = chatOwner != nil
      chromeSetup?.close()
      chromeSetup = nil
      chatOwner = owner
      scheduleUpdateProbe()
      chatViewer.reset()
      model.chat.stop()
      model.setWindowMode(.status)
      model.chatPane = .opening
      if !switchingChatWorkspace {
        if owner != nil {
          if window.isVisible { showWindow() }
        } else if wasChat {
          showNativeWindow()
        }
      }
    }
    // A switch briefly has no verified owner. Only present the final destination.
    if switchingChatWorkspace, !model.busy {
      switchingChatWorkspace = false
      showWindow()
    }
    guard owner != nil else { return }
    if !model.computersAvailable { chatViewer.reset() }
    if let chromeSetup {
      if model.chromeAvailable, model.runtime.status == "online", chromeSetup.isVisible {
        chromeSetup.update(profiles: model.chromeProfiles)
      } else {
        chromeSetup.close()
        self.chromeSetup = nil
      }
    }
    model.chat.update(model.chatComputer)
  }

  @objc private func showWindow() {
    openChatWindow(settings: false)
  }

  private func openChatWindow(settings: Bool) {
    guard !terminating else { return }
    guard let owner = model.chatIdentity else {
      showNativeWindow()
      return
    }
    if model.chatPane == .failure { model.chatPane = .opening }
    model.openChat(
      settings: settings,
      onRequest: { [weak self] request in
        guard let self, !terminating, model.chatIdentity == owner else { return }
        present(request)
      },
      onOpened: { [weak self] in
        guard let self, model.chatIdentity == owner else { return }
        model.chat.update(model.chatComputer)
        if model.windowMode == .status && model.chatPane == .opening { window.orderOut(nil) }
      },
      onFailure: { [weak self] in
        guard let self, !terminating, model.chatIdentity == owner else { return }
        model.setWindowMode(.status)
        model.chatPane = .failure
        showNativeWindow()
      })
  }

  private func confirm(_ title: String, _ detail: String, _ action: String, input: NSTextField? = nil) -> Bool {
    guard let owner = model.chatIdentity, !model.busy else { return false }
    let alert = NSAlert()
    alert.messageText = title
    alert.informativeText = detail
    alert.addButton(withTitle: action)
    alert.addButton(withTitle: "Cancel")
    if let input {
      alert.accessoryView = input
      alert.window.initialFirstResponder = input
    }
    NSApplication.shared.activate(ignoringOtherApps: true)
    return alert.runModal() == .alertFirstButtonReturn && owner == model.chatIdentity && !model.busy
  }

  private func manageProfiles(_ request: DesktopChatRequest) {
    guard model.chromeAvailable, model.runtime.status == "online", !model.busy else { return }
    // Older chat pages request an AppKit prompt. The new actions come only
    // from a trusted activation in the matching in-window control.
    if request.action == .stopAllProfiles || request.action == .stopAllChrome {
      let active = model.chromeProfiles.filter { $0.active > 0 }
      guard active.count > 1,
        request.action == .stopAllChrome
          || confirm("Stop all Chrome tasks?", "This stops tasks in all active profiles.", "Stop all")
      else { return }
      for profile in active { model.manageChrome(profile) }
      return
    }
    guard let profile = model.chromeProfiles.first(where: { $0.id == request.profileId }) else { return }
    if request.action == .saveChromeName, let name = request.profileName {
      model.manageChrome(profile, name: name)
      return
    }
    if request.action == .renameProfile {
      let name = NSTextField(frame: NSRect(x: 0, y: 0, width: 260, height: 24))
      name.stringValue = profile.name
      guard confirm("Rename Chrome profile", "Choose a name for this profile in Okou.", "Save", input: name)
      else { return }
      let value = name.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
      if !value.isEmpty { model.manageChrome(profile, name: String(value.prefix(40))) }
    } else if profile.active > 0,
      request.action == .stopChromeProfile
        || (request.action == .stopProfile && confirm("Stop Chrome tasks?", "Stop tasks in \(profile.name).", "Stop"))
    {
      model.manageChrome(profile)
    }
  }

  private func present(_ request: DesktopChatRequest) {
    switch request.action {
    case .agent:
      guard model.canShow(.computers), let id = request.connectionId, let name = request.agentName
      else { return }
      chatViewer.open(id: id, mode: .agent(name), sessionId: nil, model: model)
    case .desktop, .terminal:
      guard model.canShow(.computers), let id = request.connectionId,
        request.action == .terminal || id != model.localConnectionId
      else { return }
      chatViewer.open(
        id: id, mode: request.action == .desktop ? .desktop : .terminal,
        sessionId: request.sessionId, model: model)
    case .chrome, .permissions:
      guard request.action != .chrome || model.chromeAvailable else { return }
      model.setWindowMode(.status)
      model.chatPane = request.action == .chrome ? .chrome : .permissions
      showNativeWindow()
    case .logs: showLogs()
    // Older web clients can still request the native panel.
    case .settings: showNativeSettings()
    case .keepAwake, .allowSleep:
      model.setKeepAwake(request.action == .keepAwake)
    case .accessMenu:
      guard model.runtime.status == "online", let access = model.accessState,
        !access.services.isEmpty, !model.accessUpdating
      else { return }
      let choices = accessMenu(access.serviceOptions, open: model.accessPhase.isOpen, enabled: true)
      choices.popUp(positioning: nil, at: NSEvent.mouseLocation, in: nil)
    case .enableAccessibility, .enableScreenRecording:
      model.requestPermission(screenRecording: request.action == .enableScreenRecording)
    case .accessibilitySettings, .recordingSettings:
      model.openPermissionSettings(request.action == .recordingSettings ? "ScreenCapture" : "Accessibility")
    case .revealChrome:
      guard model.chromeAvailable, model.runtime.status == "online", !model.busy else { return }
      model.showChromeFolder()
    case .goOnline, .goOffline:
      guard !model.busy, model.ready, !["disabled", "connecting", "stopping"].contains(model.runtime.status),
        model.online != (request.action == .goOnline)
      else { return }
      toggleOnline()
    case .installChrome:
      guard model.chromeAvailable, model.runtime.status == "online" else { return }
      if chromeSetup?.isVisible != true {
        chromeSetup = ChromeSetupPanel(profiles: model.chromeProfiles, revealFolder: model.revealChromeExtension)
      }
      NSApplication.shared.activate(ignoringOtherApps: true)
      chromeSetup?.present()
    case .renameProfile, .stopProfile, .stopAllProfiles, .saveChromeName, .stopChromeProfile, .stopAllChrome:
      manageProfiles(request)
    case .switchWorkspace:
      guard !model.busy, let owner = model.chatIdentity, let id = request.organizationId else { return }
      switchingChatWorkspace = true
      model.switchChatWorkspace(to: id, owner: owner)
    case .signOut:
      guard !model.busy else { return }
      model.signOut()
    case .confirmWorkspace:
      if confirm("Switch workspace?", "This disconnects this Mac from the current workspace.", "Continue") {
        model.switchWorkspace()
      }
    case .confirmSignOut:
      if confirm("Sign out of Okou?", "This disconnects this Mac and closes the chat window.", "Sign out") {
        model.signOut()
      }
    case .updates:
      if model.canCheckForUpdates { checkForUpdates() }
    case .online, .offline:
      let online = request.action == .online
      guard model.ready, model.online != online, model.runtime.status != "disabled",
        confirm(
          online ? "Bring this Mac online?" : "Take this Mac offline?",
          online ? "People with desktop access can view and control this Mac while it’s online."
            : "This disconnects active sessions on this Mac.",
          online ? "Go online" : "Go offline"),
        model.ready, model.online != online, model.runtime.status != "disabled"
      else { return }
      toggleOnline()
    }
  }
}
