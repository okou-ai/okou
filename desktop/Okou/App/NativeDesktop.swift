import AppKit
import ClerkKit
import OkouCore

/// The host owns the application event loop. Keep this instance alive until termination.
@MainActor
public final class NativeDesktop {
  private let requestQuit: @MainActor @Sendable () -> Void
  private var controller: DesktopController?
  private var lockDescriptor: Int32 = -1

  public init(requestQuit: @escaping @MainActor @Sendable () -> Void) {
    self.requestQuit = requestQuit
  }

  public func start() {
    guard controller == nil, lockDescriptor < 0 else { return }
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
        requestQuit()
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
        requestQuit()
        return
      }
      phase = .profile
      let desktopModel = try DesktopModel(configuration: configuration, profile: profile)
      phase = .instanceLock
      lockDescriptor = try DesktopInstanceLock.acquire(
        at: profile.directory.appendingPathComponent("native-desktop.lock"))
      // A diagnostic or relaunch must be able to quit without draining an unstarted host.
      if readOnlyVolume, relaunchFromApplications(runningVersion: desktopModel.version) { return }
      let controller = DesktopController(model: desktopModel, requestQuit: requestQuit)
      self.controller = controller
      phase = .updater
      try controller.start()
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
      requestQuit()
    }
  }

  public func setActive(_ active: Bool) {
    DesktopTelemetry.hangs?.setActive(active)
    if active { controller?.activate() }
  }

  public func open(_ urls: [URL]) { controller?.open(urls) }

  public func reopen() { controller?.showWindow() }

  /// Only the first deferred quit receives a reply, after the local host has drained.
  public func prepareForTermination(
    reply: @escaping @MainActor () -> Void
  ) -> NSApplication.TerminateReply {
    guard let controller else { return .terminateNow }
    controller.shutdown(completion: reply)
    return .terminateLater
  }

  public func releaseInstanceLock() {
    guard lockDescriptor >= 0 else { return }
    close(lockDescriptor)
    lockDescriptor = -1
  }

  private func smokeTest(configuration: DesktopConfiguration) throws {
    guard let identifier = Bundle.main.bundleIdentifier, configuration.product == "okou",
      FileManager.default.isExecutableFile(atPath: DesktopModel.agentDesktopURL.path),
      FileManager.default.isExecutableFile(atPath: DesktopModel.agentDesktopHelperURL.path)
    else {
      throw DesktopFailure("invalid_package", "Native app package is incomplete")
    }
    // Chrome setup artwork is compiled into the app bundle separately from the native library.
    for step in ["address", "developer", "drag", "folder", "load"] {
      guard let url = Bundle.main.url(forResource: "chrome-\(step)@2x", withExtension: "png"),
        NSImage(contentsOf: url) != nil
      else { throw DesktopFailure("invalid_package", "Missing Chrome setup artwork for \(step)") }
    }
    try DesktopChat.smokeTest()
    let proof: JSONValue = .object([
      "bundleId": .string(identifier), "native": .bool(true),
      "version": .string(
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as! String),
      "capabilities": .strings(NodeProcessManager.capabilities),
    ])
    print(proof.formatted)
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
      ) { @Sendable [requestQuit] _, _ in
        Task { @MainActor in requestQuit() }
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
    requestQuit()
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
    requestQuit()
    return true
  }
}
