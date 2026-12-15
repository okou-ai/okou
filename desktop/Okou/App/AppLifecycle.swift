import AppKit
import ClerkKit
import OkouCore
import Sparkle
import SwiftUI

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate, NSToolbarDelegate,
  SPUUpdaterDelegate
{
  private static let wordmarkItem = NSToolbarItem.Identifier("okou.wordmark")
  private static let modeSwitchItem = NSToolbarItem.Identifier("okou.modeSwitch")
  private static let backgroundUpdateVersionKey = "desktopBackgroundUpdateRelaunchVersion"
  private var wordmarkView: NSImageView?
  private var modeSwitchControl: NSSegmentedControl?
  private var window: NSWindow!
  private var model: DesktopModel!
  private let chat = DesktopChat()
  private var primaryPending = false
  private var launchTimeout: Task<Void, Never>?
  private var statusItem: NSStatusItem!
  private var defaultTrayImage: NSImage?
  private var orangeTrayImage: NSImage?
  private var updater: SPUUpdater?
  private var updateDriver: DesktopUpdateDriver?
  private var updateInstalling = false
  private var requiredCheckPending = false
  private var pendingUpdate: (() -> Void)?
  private var automaticUpdateVersion: String?
  private var terminating = false
  private var menuRefreshPending = false
  private var lockDescriptor: Int32 = -1
  private lazy var checkForUpdatesItem = item(
    "Check for Updates...", action: #selector(checkForUpdates), enabled: false)
  private lazy var settingsItem = item("Settings...", action: #selector(showSettings), key: ",")
  private lazy var statusViewItem = item("Status", action: #selector(showStatus), key: "1")
  private lazy var logsViewItem = item("Logs", action: #selector(showLogs), key: "2")
  private lazy var settingsViewItem = item("Settings", action: #selector(showSettings), key: "3")
  private lazy var mainMenu = makeMainMenu()

  func applicationDidFinishLaunching(_ notification: Notification) {
    // GUI apps inherit a 256-FD soft limit on macOS; raise it early so multiple
    // pipe sessions and network connections do not hit EMFILE.
    _ = CommandExecutor.raiseOpenFileLimit()
    let diagnosticRun =
      CommandLine.arguments.contains("--smoke-test")
      || CommandLine.arguments.contains("--auth-smoke-test")
    if !diagnosticRun {
      let identifier = Bundle.main.bundleIdentifier!
      DesktopTelemetry.start(
        dsn: Bundle.main.object(forInfoDictionaryKey: "OkouSentryDSN") as? String,
        version: Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String,
        environment: identifier == "ai.okou.desktop" ? "production" : "development",
        cacheDirectory: FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
          .appendingPathComponent(identifier).appendingPathComponent("sentry-desktop-main"))
    }
    do {
      let configuration = try DesktopConfiguration.load()
      if CommandLine.arguments.contains("--smoke-test") {
        try smokeTest(configuration: configuration)
        NSApplication.shared.terminate(nil)
        return
      }
      if CommandLine.arguments.contains("--auth-smoke-test") {
        DesktopModel.configureAuthentication(configuration)
        let proof: JSONValue = .object([
          "keychainService": .string(DesktopModel.authKeychainService),
          "signedIn": .bool(Clerk.shared.session != nil),
        ])
        print(proof.formatted)
        NSApplication.shared.terminate(nil)
        return
      }
      model = try DesktopModel(configuration: configuration)
      let profileDirectory = model.preferences.url.deletingLastPathComponent()
      lockDescriptor = try DesktopInstanceLock.acquire(
        at: profileDirectory.appendingPathComponent("native-desktop.lock"))
      window = NSWindow(
        contentRect: NSRect(x: 0, y: 0, width: 1024, height: 700),
        styleMask: [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView],
        backing: .buffered,
        defer: false)
      window.minSize = NSSize(width: 840, height: 580)
      window.title = Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String ?? "Okou"
      window.titleVisibility = .hidden
      window.toolbarStyle = .unifiedCompact
      window.titlebarAppearsTransparent = true
      let toolbar = NSToolbar(identifier: "okou.main")
      toolbar.delegate = self
      toolbar.displayMode = .iconOnly
      toolbar.centeredItemIdentifiers = [Self.modeSwitchItem]
      window.toolbar = toolbar
      window.isReleasedWhenClosed = false
      window.isMovableByWindowBackground = true
      window.collectionBehavior = [.fullScreenNone]
      window.delegate = self
      let hostingView = NSHostingView(rootView: DesktopView(model: model))
      // Prevent SwiftUI intrinsic content size from expanding NSWindow beyond screen/Metal limits.
      hostingView.sizingOptions = []
      window.contentView = hostingView
      // Enforce minimum window size after assigning NSHostingView so users cannot drag it smaller.
      window.contentMinSize = NSSize(width: 840, height: 580)
      window.minSize = NSSize(width: 840, height: 580)
      window.titlebarSeparatorStyle = .none
      window.center()
      let backgroundUpdateVersion = UserDefaults.standard.string(
        forKey: Self.backgroundUpdateVersionKey)
      UserDefaults.standard.removeObject(forKey: Self.backgroundUpdateVersionKey)
      chat.onEvent = { [weak self] event in self?.chatEvent(event) }
      model.didSignIn = { [weak self] in self?.routePrimary() }
      if backgroundUpdateVersion != model.version && !Self.loginItemLaunch {
        primaryPending = true
        // Keep sign-in and retry controls reachable if restoring Clerk stalls.
        launchTimeout = Task { [weak self] in
          do { try await Task.sleep(for: .seconds(15)) } catch { return }
          guard let self, self.primaryPending else { return }
          self.primaryPending = false
          self.showWindow()
        }
      }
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
      updateStatusButton()
      model.didChange = { [weak self] in
        self?.reconcileWindows()
        self?.scheduleMenus()
        self?.installPendingUpdateWhenIdle()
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
        try updater.start()
      }
      model.requestRequiredUpdate = { [weak self] in
        self?.showWindow()
        self?.checkRequiredUpdate()
      }
      model.checkForUpdates = { [weak self] in self?.checkForUpdates() }
      scheduleMenus()
      model.start()
      NSWorkspace.shared.notificationCenter.addObserver(
        self, selector: #selector(workspaceDidWake), name: NSWorkspace.didWakeNotification,
        object: nil)
    } catch {
      if diagnosticRun {
        FileHandle.standardError.write(Data("Desktop startup check failed.\n".utf8))
        exit(EXIT_FAILURE)
      }
      DesktopTelemetry.captureStartupFailure()
      let alert = NSAlert()
      alert.messageText = "Unable to start Okou"
      alert.informativeText = error.localizedDescription
      alert.runModal()
      DesktopTelemetry.close()
      NSApplication.shared.terminate(nil)
    }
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
      let control = NSSegmentedControl(
        labels: ["Status", "Logs", "Settings"],
        trackingMode: .selectOne,
        target: self,
        action: #selector(modeSwitchChanged(_:)))
      control.segmentStyle = .automatic
      for segment in 0..<control.segmentCount { control.setWidth(72, forSegment: segment) }
      control.selectedSegment = model?.windowMode.rawValue ?? WindowMode.status.rawValue
      modeSwitchControl = control
      let item = NSToolbarItem(itemIdentifier: itemIdentifier)
      item.label = "View"
      item.view = control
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
  private func syncToolbarModeSwitch() {
    guard let toolbar = window?.toolbar, model != nil else { return }
    let shouldShow = model.ready && !model.preparing && !model.compatibility.required
    let existingIndex = toolbar.items.firstIndex { $0.itemIdentifier == Self.modeSwitchItem }
    if shouldShow {
      if existingIndex == nil {
        toolbar.insertItem(withItemIdentifier: Self.modeSwitchItem, at: toolbar.items.count)
        toolbar.insertItem(withItemIdentifier: .flexibleSpace, at: toolbar.items.count)
      }
      if modeSwitchControl?.selectedSegment != model.windowMode.rawValue {
        modeSwitchControl?.selectedSegment = model.windowMode.rawValue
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
  func windowDidUpdate(_ notification: Notification) {
    guard let contentView = window?.contentView else { return }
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
    try chat.smokeTest()
    let proof: JSONValue = .object([
      "chatSandbox": .bool(true),
      "bundleId": .string(Bundle.main.bundleIdentifier!), "native": .bool(true),
      "version": .string(
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as! String),
      "capabilities": .strings(CommandExecutor.capabilities),
    ])
    print(proof.formatted)
  }
  private static var loginItemLaunch: Bool {
    NSAppleEventManager.shared().currentAppleEvent?
      .paramDescriptor(forKeyword: AEKeyword(keyAEPropData))?.enumCodeValue
      == OSType(keyAELaunchedAsLogInItem)
  }

  @objc private func openPrimary() {
    Task {
      await model.synchronizeSession()
      routePrimary()
    }
  }

  private func routePrimary() {
    primaryPending = true
    reconcileWindows()
  }

  private func reconcileWindows() {
    guard !terminating, !updateInstalling else { return }
    if chat.identity != nil, chat.identity != model.chatIdentity {
      chat.stop()
      primaryPending = true
    }
    guard primaryPending, !model.busy, !model.preparing || model.compatibility.required else {
      return
    }
    launchTimeout?.cancel()
    primaryPending = false
    guard model.chatEnabled, let identity = model.chatIdentity else {
      chat.stop()
      showWindow()
      return
    }
    window.orderOut(nil)
    chat.open(identity: identity, model: model)
  }

  private func chatEvent(_ event: DesktopChat.Event) {
    switch event {
    case .ready:
      NSApplication.shared.setActivationPolicy(.regular)
      window.orderOut(nil)
    case .controls: showStatus()
    case .signOut:
      chat.stop()
      model.signOut()
      showWindow()
    case .workspace:
      chat.stop()
      showWindow()
      model.switchWorkspace()
    case .quit: quit()
    case .failed:
      model.error = "Couldn’t open chat. Choose Open Okou to retry."
      showWindow()
    case .hidden:
      if !window.isVisible { NSApplication.shared.setActivationPolicy(.accessory) }
      installPendingUpdateWhenIdle()
    case .visible:
      NSApplication.shared.setActivationPolicy(.regular)
    }
  }

  @objc private func showWindow() {
    NSApplication.shared.setActivationPolicy(.regular)
    window?.makeKeyAndOrderFront(nil)
    NSApplication.shared.activate(ignoringOtherApps: true)
  }
  func applicationDidBecomeActive(_ notification: Notification) {
    guard model != nil, !terminating, !updateInstalling else { return }
    Task {
      await model.checkCompatibility()
      await model.synchronizeSession()
    }
  }
  @objc private func workspaceDidWake(_ notification: Notification) {
    guard model != nil, !terminating, !updateInstalling else { return }
    Task { await model.synchronizeSession() }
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
      // A scheduled check may already own Sparkle at launch. Resume the
      // required foreground cycle when it finishes rather than losing it.
      requiredCheckPending = true
    }
  }
  func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool
  {
    openPrimary()
    return false
  }
  func windowShouldClose(_ sender: NSWindow) -> Bool {
    sender.orderOut(nil)
    if !chat.isVisible { NSApplication.shared.setActivationPolicy(.accessory) }
    return false
  }
  func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }
  func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
    guard model != nil, !terminating else { return .terminateNow }
    if model.runtime.busy {
      let alert = NSAlert()
      alert.messageText = "Computer Use is running a command"
      alert.informativeText =
        "Quitting will wait for the current command to finish and report its result."
      alert.addButton(withTitle: "Quit when finished")
      alert.addButton(withTitle: "Cancel")
      if alert.runModal() != .alertFirstButtonReturn { return .terminateCancel }
    }
    terminating = true
    Task {
      chat.stop()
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
  private static func formatClockTime(_ date: Date) -> String {
    let formatter = DateFormatter()
    formatter.dateFormat = "HH:mm"
    return formatter.string(from: date)
  }
  private func updateStatusButton() {
    guard let button = statusItem?.button else { return }
    let phase = model?.accessPhase ?? .off
    button.toolTip = model?.accessState.map { "Okou · \($0.menuItemTitle(at: model.accessNow))" } ?? "Okou"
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
    updateStatusButton()
    let menu = NSMenu()
    menu.autoenablesItems = false
    menu.addItem(
      item(
        "Okou · \(model.compatibility.required ? "Update required" : model.online ? model.statusLabel : model.ready ? "Offline" : "Needs setup")",
        enabled: false))
    if let access = model.accessState, let services = access.services {
      func accessItem(_ title: String, _ target: ServicePolicy.Service) -> NSMenuItem {
        let entry = item(title)
        let choices = NSMenu()
        choices.autoenablesItems = false
        if target == .fs || target == .exec {
          choices.addItem(item("Commands can still read and write files with file access off.", enabled: false))
          choices.addItem(.separator())
        }
        for option in ServiceAccessOption.allCases {
          let choice = item(option.title, action: #selector(changePermission(_:)), enabled: !model.accessUpdating)
          choice.representedObject = HostRuntime.AccessChange.service(target, option)
          choices.addItem(choice)
        }
        entry.submenu = choices
        return entry
      }
      let destination: NSMenu
      if access.batchAccess {
        let entry = accessItem(access.serviceSummary(at: model.accessNow), .all)
        menu.addItem(entry)
        destination = entry.submenu ?? menu
        destination.addItem(.separator())
      } else {
        if services.first?.service != .mac {
          menu.addItem(item(access.serviceSummary(at: model.accessNow), enabled: false))
        }
        destination = menu
      }
      for policy in services {
        destination.addItem(accessItem("\(policy.title) · \(policy.label(at: model.accessNow))", policy.service))
      }
    } else if let access = model.accessState {
      let phase = access.phase(at: model.accessNow)
      let accessItem = item(access.menuItemTitle(at: model.accessNow))
      let submenu = NSMenu()
      submenu.autoenablesItems = false
      if case .timed(let expiresAt, _, _) = phase {
        submenu.addItem(item("Until \(Self.formatClockTime(expiresAt))", enabled: false))
        submenu.addItem(.separator())
      }
      submenu.addItem(
        item(
          RemoteDeviceAccessOption.hours1.menuActionTitle(currentlyOpen: phase.isOpen),
          action: #selector(extendAccess1h), enabled: !model.accessUpdating))
      submenu.addItem(
        item(
          RemoteDeviceAccessOption.hours2.menuActionTitle(currentlyOpen: phase.isOpen),
          action: #selector(extendAccess2h), enabled: !model.accessUpdating))
      submenu.addItem(
        item(
          RemoteDeviceAccessOption.hours24.menuActionTitle(currentlyOpen: phase.isOpen),
          action: #selector(extendAccess24h), enabled: !model.accessUpdating))
      let alwaysItem = item(
        RemoteDeviceAccessOption.always.menuActionTitle(currentlyOpen: phase.isOpen),
        action: #selector(allowAccessAlways), enabled: !model.accessUpdating)
      alwaysItem.state = phase == .always ? .on : .off
      submenu.addItem(alwaysItem)
      if phase.isOpen {
        submenu.addItem(.separator())
        submenu.addItem(
          item(
            RemoteDeviceAccessOption.off.menuActionTitle(currentlyOpen: true),
            action: #selector(turnOffAccess), enabled: !model.accessUpdating))
      }
      accessItem.submenu = submenu
      menu.addItem(accessItem)
    }
    menu.addItem(.separator())
    menu.addItem(item("Open Okou", action: #selector(openPrimary)))
    if model.ready {
      menu.addItem(item("Logs", action: #selector(showLogs)))
      menu.addItem(item("Settings...", action: #selector(showSettings)))
    }
    if !model.preparing && !model.signedIn {
      menu.addItem(item("Sign in to Okou", action: #selector(signIn), enabled: !model.busy))
    }
    menu.addItem(.separator())
    menu.addItem(
      item(
        model.online ? "Go offline" : "Go online", action: #selector(toggleOnline),
        enabled: !model.busy && model.ready))
    menu.addItem(item("Quit Okou", action: #selector(quit)))
    statusItem?.menu = menu

    syncToolbarModeSwitch()
    updateMainMenu()
  }
  private func updateMainMenu() {
    let main = mainMenu
    let canCheckForUpdates = updater?.canCheckForUpdates == true
    if checkForUpdatesItem.isEnabled != canCheckForUpdates {
      checkForUpdatesItem.isEnabled = canCheckForUpdates
    }
    if model.canCheckForUpdates != canCheckForUpdates {
      model.canCheckForUpdates = canCheckForUpdates
    }
    let modeSwitchEnabled = model.ready && !model.preparing && !model.compatibility.required
    let viewItems: [(NSMenuItem, WindowMode)] = [
      (statusViewItem, .status), (logsViewItem, .logs), (settingsViewItem, .settings),
    ]
    for (menuItem, mode) in viewItems {
      if menuItem.isEnabled != modeSwitchEnabled { menuItem.isEnabled = modeSwitchEnabled }
      let state: NSControl.StateValue = model.windowMode == mode ? .on : .off
      if menuItem.state != state { menuItem.state = state }
    }
    if settingsItem.isEnabled != modeSwitchEnabled { settingsItem.isEnabled = modeSwitchEnabled }
    // Replacing the main menu makes AppKit re-read input sources for its shortcuts.
    // Permission polls and heartbeats only need to update the existing menu items.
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
    viewMenu.addItem(statusViewItem)
    viewMenu.addItem(logsViewItem)
    viewMenu.addItem(settingsViewItem)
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
    guard let change = sender.representedObject as? HostRuntime.AccessChange else { return }
    model.setAccess(change)
  }

  @objc private func extendAccess1h() { model.setAccess(.device(.hours1)) }
  @objc private func extendAccess2h() { model.setAccess(.device(.hours2)) }
  @objc private func extendAccess24h() { model.setAccess(.device(.hours24)) }
  @objc private func allowAccessAlways() { model.setAccess(.device(.always)) }
  @objc private func turnOffAccess() { model.setAccess(.device(.off)) }
  @objc private func modeSwitchChanged(_ sender: NSSegmentedControl) {
    guard let mode = WindowMode(rawValue: sender.selectedSegment) else { return }
    model.setWindowMode(mode)
  }
  @objc private func showStatus() {
    model.setWindowMode(.status)
    showWindow()
  }
  @objc private func showLogs() {
    model.setWindowMode(.logs)
    showWindow()
  }
  @objc private func showSettings() {
    model.setWindowMode(.settings)
    showWindow()
  }
  @objc private func about() { NSApplication.shared.orderFrontStandardAboutPanel(nil) }
  @objc private func quit() { NSApplication.shared.terminate(nil) }
  @objc private func checkForUpdates() { updater?.checkForUpdates() }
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
    updateDriver?.finishCycle()
    automaticUpdateVersion = nil
    if let error, model.compatibility.required, !model.upgradePhase.failed {
      model.upgradePhase = .failed(DesktopUpdateDriver.failureMessage(error))
    }
    if error != nil {
      updateInstalling = false
      UserDefaults.standard.removeObject(forKey: Self.backgroundUpdateVersionKey)
    }
    if requiredCheckPending, model.compatibility.required, pendingUpdate == nil, !updateInstalling {
      requiredCheckPending = false
      DispatchQueue.main.async { [weak self] in self?.checkRequiredUpdate() }
    }
    scheduleMenus()
  }
  func updater(
    _ updater: SPUUpdater, willInstallUpdateOnQuit item: SUAppcastItem,
    immediateInstallationBlock: @escaping () -> Void
  ) -> Bool {
    automaticUpdateVersion = item.versionString
    pendingUpdate = immediateInstallationBlock
    installPendingUpdateWhenIdle()
    return true
  }
  func updaterWillRelaunchApplication(_ updater: SPUUpdater) {
    guard let automaticUpdateVersion, !model.compatibility.required,
      !NSApplication.shared.isActive
    else { return }
    // Sparkle reopens the bundle through Launch Services. Keep only this
    // background update's next launch in the menu bar, including across replacement.
    UserDefaults.standard.set(automaticUpdateVersion, forKey: Self.backgroundUpdateVersionKey)
  }
  private func installPendingUpdateWhenIdle() {
    guard !terminating, !updateInstalling, !model.busy,
      (model.compatibility.required || !chat.blocksUpdate),
      let install = pendingUpdate
    else { return }
    pendingUpdate = nil
    Task {
      if !model.compatibility.required {
        let ready = await model.waitForUpdateWindow()
        if (!ready || chat.blocksUpdate) && !model.compatibility.required {
          pendingUpdate = install
          return
        }
      }
      guard !terminating else { return }
      if model.compatibility.required {
        guard let automaticUpdateVersion, model.compatibility.permitsUpdate(automaticUpdateVersion)
        else {
          model.upgradePhase = .failed("No update meeting the minimum version is available")
          return
        }
      }
      updateInstalling = true
      if model.compatibility.required {
        await model.drainForUpgrade()
        model.upgradePhase = .installing
      }
      chat.stop()
      await model.stopForUpdate()
      install()
    }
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
