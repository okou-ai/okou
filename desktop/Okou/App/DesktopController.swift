import AppKit
import OkouCore

/// Owns the windows, menus and services for the profile holding the instance lock.
@MainActor
final class DesktopController: NSObject {
  private static let backgroundUpdateVersionKey = "desktopBackgroundUpdateRelaunchVersion"
  private let model: DesktopModel
  private let window: DesktopWindowController
  private let updates: DesktopUpdates
  private let requestQuit: @MainActor @Sendable () -> Void
  private var chatOwner: DesktopSessionIdentity?
  private var switchingChatWorkspace = false
  private var openWhenReady = false
  private var chromeSetup: ChromeSetupPanel?
  private let chatViewer = ChatViewerWindow()
  private var statusItem: NSStatusItem?
  private var defaultTrayImage: NSImage?
  private var orangeTrayImage: NSImage?
  private var terminating = false
  private var menuRefreshPending = false
  private var installedStatusMenu: StatusMenuState?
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

  init(model: DesktopModel, requestQuit: @escaping @MainActor @Sendable () -> Void) {
    self.model = model
    self.requestQuit = requestQuit
    window = DesktopWindowController(model: model)
    updates = DesktopUpdates(model: model)
  }

  func start() throws {
    // Older releases leave this one-shot flag when replacing the app in the background.
    let backgroundUpdateVersion = UserDefaults.standard.string(
      forKey: Self.backgroundUpdateVersionKey)
    UserDefaults.standard.removeObject(forKey: Self.backgroundUpdateVersionKey)
    openWhenReady = backgroundUpdateVersion != model.version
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
    try updates.start()
    // Clerk presents a sheet, including for grants initiated from the menu bar.
    model.showChat = { [weak self] in self?.showWindow() }
    model.showAccessWindow = { [weak self] in
      guard let self else { return }
      if model.chatIdentity != nil { showNativeSettings() } else { window.show() }
    }
    model.requestRequiredUpdate = { [weak self] in
      self?.window.show()
      self?.updates.checkRequiredUpdate()
    }
    model.checkForUpdates = { [weak self] in self?.checkForUpdates() }
    NotificationCenter.default.addObserver(
      self, selector: #selector(nativeWindowFocused), name: NSWindow.didBecomeKeyNotification,
      object: nil)
    scheduleMenus()
    model.start()
    NSWorkspace.shared.notificationCenter.addObserver(
      self, selector: #selector(workspaceDidWake), name: NSWorkspace.didWakeNotification,
      object: nil)
  }

  func activate() {
    guard !terminating else { return }
    Task {
      await model.refreshPermissions()
      await model.checkCompatibility()
      await model.synchronizeSession()
    }
  }

  @objc private func workspaceDidWake(_ notification: Notification) {
    guard !terminating else { return }
    updates.scheduleUpdateProbe()
    Task { await model.synchronizeSession() }
  }

  func open(_ urls: [URL]) {
    guard !terminating, let owner = chatOwner, model.chatIdentity == owner,
      let identifier = Bundle.main.bundleIdentifier
    else { return }
    for url in urls {
      if let result = DesktopConnectorReturn(url, bundleIdentifier: identifier) {
        model.chat.resumeConnector(result)
      }
    }
  }

  func receiveChat(_ value: String) {
    if !terminating { model.chat.receive(value) }
  }

  func receiveApproval(_ value: String) {
    if !terminating { model.receiveApproval(value) }
  }

  @objc private func nativeWindowFocused(_ notification: Notification) {
    guard !terminating, notification.object is DesktopWindow else { return }
    if NSApp.mainMenu !== mainMenu { NSApp.mainMenu = mainMenu }
  }

  func shutdown(completion: @escaping @MainActor () -> Void) {
    guard !terminating else { return }
    terminating = true
    NotificationCenter.default.removeObserver(self)
    NSWorkspace.shared.notificationCenter.removeObserver(
      self, name: NSWorkspace.didWakeNotification, object: nil)
    updates.stop()
    chatViewer.reset()
    Task {
      await model.shutdown()
      DesktopTelemetry.close()
      completion()
    }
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
  private func updateStatusButton(
    phase: RemoteDeviceAccessPhase, accessTitle: String?, pendingApprovals: Int
  ) {
    guard let button = statusItem?.button else { return }
    let approvalSummary =
      pendingApprovals > 0
      ? (pendingApprovals == 1 ? "1 pending approval" : "\(pendingApprovals) pending approvals")
      : nil
    let tooltipParts = ["Okou", accessTitle, approvalSummary].compactMap { $0 }
    button.toolTip = tooltipParts.joined(separator: " · ")
    switch phase {
    case .off:
      button.image = defaultTrayImage
      if pendingApprovals > 0 {
        button.imagePosition = .imageLeading
        button.attributedTitle = NSAttributedString(
          string: " \(pendingApprovals)",
          attributes: [.font: NSFont.monospacedDigitSystemFont(ofSize: 12.5, weight: .medium)])
      } else {
        button.imagePosition = .imageOnly
        button.attributedTitle = NSAttributedString(string: "")
      }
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
    updateStatusItem()
    window.syncToolbarModeSwitch()
    updateMainMenu()
    syncChat()
  }
  private struct StatusMenuState: Equatable {
    let status: String
    let pendingApprovalCount: Int
    let accessTitle: String?
    let options: [ServiceAccessOption]
    let accessOpen: Bool
    let canChangeAccess: Bool
    let ready: Bool
    let signInEnabled: Bool?
    let reconnectEnabled: Bool?
  }
  private func updateStatusItem() {
    guard let statusItem else { return }
    let access = model.accessState
    let presentation = access?.presentation(at: Date())
    let phase = presentation?.phase ?? .off
    let accessTitle = presentation?.menuItemTitle
    let pendingApprovals = model.pendingApprovalCount
    updateStatusButton(phase: phase, accessTitle: accessTitle, pendingApprovals: pendingApprovals)

    let ready = model.ready
    let available = access.flatMap { $0.services.isEmpty ? nil : $0 }
    let status = model.online || ready ? model.statusLabel : "Needs setup"
    let state = StatusMenuState(
      status: model.compatibility.required ? "Update required" : status,
      pendingApprovalCount: pendingApprovals,
      accessTitle: available == nil ? nil : accessTitle,
      options: available?.serviceOptions ?? [],
      accessOpen: phase.isOpen,
      canChangeAccess: available != nil && !model.accessUpdating,
      ready: ready || model.chatIdentity != nil,
      signInEnabled: model.destination == .signIn && !model.compatibility.required ? !model.busy : nil,
      reconnectEnabled: model.canReconnect ? !model.busy : nil)
    guard state != installedStatusMenu else { return }
    installedStatusMenu = state
    statusItem.menu = makeStatusMenu(state)
  }
  // Menu bar and legacy chat clients use AppKit. Web content cannot grant computer access.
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
    if state.pendingApprovalCount > 0 {
      let title =
        state.pendingApprovalCount == 1
        ? "Pending approval"
        : "Pending approvals (\(state.pendingApprovalCount))"
      menu.addItem(item(title, action: #selector(reopenPendingApproval)))
    }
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
    if let enabled = state.reconnectEnabled {
      menu.addItem(item(String(localized: "Reconnect"), action: #selector(reconnect), enabled: enabled))
    }
    menu.addItem(item("Quit Okou", action: #selector(quit)))
    return menu
  }
  private func updateMainMenu() {
    let main = mainMenu
    let canCheckForUpdates = updates.canCheckForUpdates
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
    if !model.chat.ready && NSApplication.shared.mainMenu !== main {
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
  @objc private func reconnect() { model.reconnect() }
  @objc private func reopenPendingApproval() { model.reopenPendingApproval() }
  @objc private func changePermission(_ sender: NSMenuItem) {
    guard let change = sender.representedObject as? ServiceAccessOption else { return }
    model.setAccess(change)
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
    window.show()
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
    window.show()
  }
  @objc private func about() { NSApplication.shared.orderFrontStandardAboutPanel(nil) }
  @objc private func quit() { requestQuit() }
  @objc private func checkForUpdates() { updates.checkForUpdates() }
}

extension DesktopController {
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
      updates.scheduleUpdateProbe()
      chatViewer.reset()
      model.chat.stop()
      model.setWindowMode(.status)
      model.chatPane = .opening
      if wasChat || window.isVisible { openWhenReady = true }
    }
    // A switch briefly has no verified owner. Only present the final destination.
    if switchingChatWorkspace {
      guard !model.busy else { return }
      switchingChatWorkspace = false
      openWhenReady = true
    }
    if openWhenReady { showWindow() }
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

  @objc func showWindow() {
    openChatWindow(settings: false)
  }

  private func openChatWindow(settings: Bool) {
    guard !terminating else { return }
    // Respect background starts. On explicit opens wait for a verified destination.
    openWhenReady = model.destination == .connecting && model.connectionNotice == nil
      && !model.compatibility.required
    guard !openWhenReady else { return }
    guard let owner = model.chatIdentity else {
      window.show()
      return
    }
    if model.chatPane == .failure { model.chatPane = .opening }
    if window.isVisible, model.windowMode == .status, model.chatPane == .opening {
      window.hide()
    }
    model.openChat(
      settings: settings,
      onRequest: { [weak self] request in
        guard let self, !terminating, model.chatIdentity == owner else { return }
        present(request)
      },
      onOpened: { [weak self] in
        guard let self, model.chatIdentity == owner else { return }
        model.chat.update(model.chatComputer)
      },
      onFailure: { [weak self] in
        guard let self, !terminating, model.chatIdentity == owner else { return }
        model.setWindowMode(.status)
        model.chatPane = .failure
        window.show()
      })
  }

  private func manageProfiles(_ request: DesktopChatRequest) {
    guard model.chromeAvailable, model.runtime.status == "online", !model.busy else { return }
    if request.action == .stopAllChrome {
      let active = model.chromeProfiles.filter { $0.active > 0 }
      guard active.count > 1 else { return }
      for profile in active { model.manageChrome(profile) }
      return
    }
    guard let profile = model.chromeProfiles.first(where: { $0.id == request.profileId }) else { return }
    if request.action == .saveChromeName, let name = request.profileName {
      model.manageChrome(profile, name: name)
    } else if request.action == .stopChromeProfile, profile.active > 0 {
      model.manageChrome(profile)
    }
  }

  private func present(_ request: DesktopChatRequest) {
    switch request.action {
    case .agent:
      guard model.canShow(.computers), let id = request.deviceId, let name = request.agentName
      else { return }
      chatViewer.open(id: id, mode: .agent(name), sessionId: nil, model: model)
    case .desktop, .terminal:
      guard model.canShow(.computers), let id = request.deviceId,
        request.action == .terminal || id != model.localDeviceId
      else { return }
      chatViewer.open(
        id: id, mode: request.action == .desktop ? .desktop : .terminal,
        sessionId: request.sessionId, model: model)
    case .chrome, .permissions:
      guard request.action != .chrome || model.chromeAvailable else { return }
      model.setWindowMode(.status)
      model.chatPane = request.action == .chrome ? .chrome : .permissions
      window.show()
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
    case .goOnline:
      model.reconnect()
    case .installChrome:
      guard model.chromeAvailable, model.runtime.status == "online" else { return }
      if chromeSetup?.isVisible != true {
        chromeSetup = ChromeSetupPanel(profiles: model.chromeProfiles, revealFolder: model.revealChromeExtension)
      }
      NSApplication.shared.activate(ignoringOtherApps: true)
      chromeSetup?.present()
    case .saveChromeName, .stopChromeProfile, .stopAllChrome:
      manageProfiles(request)
    case .switchWorkspace:
      guard !model.busy, let owner = model.chatIdentity, let id = request.organizationId else { return }
      switchingChatWorkspace = true
      model.switchChatWorkspace(to: id, owner: owner)
    case .signOut:
      guard !model.busy else { return }
      model.signOut()
    case .updates:
      if model.canCheckForUpdates { checkForUpdates() }
    }
  }
}
