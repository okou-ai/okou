import AppKit
import OkouCore
import SwiftUI

/// The chat and settings windows can come to the front without unmounting
/// the stream. Only replacing the viewer or closing it ends the connection.
@MainActor
final class ChatViewerWindow: NSObject, NSWindowDelegate {
  private let directory = ComputersModel()
  private var window: DesktopWindow?
  private var target: String?
  private var mode: ViewerSession.Mode?

  func open(id: String, mode: ViewerSession.Mode, sessionId: String?, model: DesktopModel) {
    guard let owner = model.chatIdentity else { return }
    NSApplication.shared.activate(ignoringOtherApps: true)
    if let window {
      window.makeKeyAndOrderFront(nil)
      if target == id && self.mode == mode,
        sessionId == nil || directory.viewer?.terminal?.current == sessionId
      { return }
      if directory.viewer != nil {
        let alert = NSAlert()
        alert.messageText = "Switch remote sessions?"
        alert.informativeText = "The current connection will close. Remote shell tasks keep running."
        alert.addButton(withTitle: "Switch")
        alert.addButton(withTitle: "Cancel")
        guard alert.runModal() == .alertFirstButtonReturn, self.window === window,
          model.chatIdentity == owner, model.canShow(.computers)
        else { return }
      }
      close()
    }
    let viewer = DesktopWindow(
      contentRect: NSRect(x: 0, y: 0, width: 1024, height: 700),
      styleMask: [.titled, .closable, .resizable, .miniaturizable], backing: .buffered, defer: false)
    viewer.title = mode == .desktop ? "Remote Desktop" : "Terminal"
    viewer.contentMinSize = NSSize(width: 720, height: 460)
    viewer.isReleasedWhenClosed = false
    viewer.collectionBehavior = [.fullScreenNone]
    viewer.delegate = self
    window = viewer
    target = id
    self.mode = mode
    directory.window = viewer
    directory.visible = true
    directory.mount(model)
    let view = ChatViewer(
      model: model, directory: directory, connectionId: id, mode: mode, sessionId: sessionId,
      close: { [weak viewer] in viewer?.performClose(nil) })
    let host = NSHostingView(rootView: view)
    host.sizingOptions = []
    viewer.contentView = host
    viewer.center()
    viewer.makeKeyAndOrderFront(nil)
  }

  func reset() {
    guard window != nil || target != nil else { return }
    close()
    directory.reset()
    target = nil
  }

  private func close() {
    window?.delegate = nil
    window?.contentView = nil
    directory.unmount()
    directory.visible = false
    directory.fullScreen = false
    directory.window = nil
    window?.close()
    window = nil
  }

  func windowShouldClose(_ sender: NSWindow) -> Bool {
    close()
    return false
  }

  func windowDidBecomeKey(_ notification: Notification) { directory.viewer?.console?.focus() }
  func windowDidResignKey(_ notification: Notification) { directory.viewer?.surface?.suspend() }
  func windowWillEnterFullScreen(_ notification: Notification) { directory.fullScreen = true }
  func windowDidEnterFullScreen(_ notification: Notification) {
    if directory.viewer?.input?.controlling == true { directory.viewer?.surface?.focus() }
  }
  func windowDidExitFullScreen(_ notification: Notification) { directory.fullScreen = false }
  func windowDidFailToEnterFullScreen(_ window: NSWindow) { directory.fullScreen = false }
}

private struct ChatViewer: View {
  @ObservedObject var model: DesktopModel
  @ObservedObject var directory: ComputersModel
  let connectionId: String
  let mode: ViewerSession.Mode
  let sessionId: String?
  let close: () -> Void
  @State private var started = false

  var body: some View {
    let inventory = directory.inventory
    // A directory fallback selection must never redirect a request to a different Mac.
    let computer = inventory.computers.first { $0.connection.id == connectionId }
    let reachable = computer?.reachable(inventory.presence[connectionId]) == true
    let supported = mode == .desktop ? computer?.supportsDesktop : computer?.supportsTerminal
    let available = reachable && supported == true
      && (mode == .terminal || connectionId != model.localConnectionId)
      && !inventory.loading && !inventory.failed && model.chatIdentity != nil && model.canShow(.computers)
    Group {
      if let session = directory.viewer {
        ViewerView(session: session, directory: directory, isStandalone: true) {
          Text(session.computer.name).fontWeight(.medium).lineLimit(1)
        }
      } else if inventory.loading || available {
        ProgressView("Connecting…")
      } else {
        ContentUnavailableView {
          Label("Computer unavailable", systemImage: "wifi.slash")
        } description: {
          Text("Check the connection and access to this computer.")
        } actions: {
          Button("Try again") { directory.refresh() }
        }
      }
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
    .onChange(of: computer, initial: true) {
      directory.checkConnection(computer)
      if let computer { inventory.selection = computer.id }
    }
    .onChange(of: available, initial: true) {
      guard available, !started, let computer, let client = model.computerClient else { return }
      directory.open(computer, client: client, mode: mode, sessionId: sessionId)
      started = directory.viewer != nil
      directory.window?.title = computer.name + (mode == .desktop ? " — Remote Desktop" : " — Terminal")
    }
    .onChange(of: directory.viewer == nil) {
      if started && directory.viewer == nil { close() }
    }
  }
}
