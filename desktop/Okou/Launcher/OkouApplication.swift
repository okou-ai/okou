import AppKit
import OkouNative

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

@MainActor
private final class AppDelegate: NSObject, NSApplicationDelegate {
  private let desktop = NativeDesktop { NSApplication.shared.terminate(nil) }

  func applicationDidFinishLaunching(_ notification: Notification) {
    desktop.start()
  }

  func applicationDidBecomeActive(_ notification: Notification) { desktop.setActive(true) }
  func applicationDidResignActive(_ notification: Notification) { desktop.setActive(false) }

  func application(_ application: NSApplication, open urls: [URL]) {
    desktop.open(urls)
  }

  func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
    desktop.reopen()
    return false
  }

  func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

  func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
    desktop.prepareForTermination { sender.reply(toApplicationShouldTerminate: true) }
  }

  func applicationWillTerminate(_ notification: Notification) {
    desktop.releaseInstanceLock()
  }
}
