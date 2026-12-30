import AppKit
import ClerkKit
import Darwin
import Foundation
import OkouCore

/// One private pipe per signed-in window. Closing the pipe retires the
/// Chromium process, including during startup.
@MainActor
final class DesktopChat {
  private let previewCredential: String?
  private let usePreviewGateway: Bool

  init(previewCredential: String?, usePreviewGateway: Bool) {
    self.previewCredential = previewCredential
    self.usePreviewGateway = usePreviewGateway
  }

  private var child: Process?
  private var input: FileHandle?
  private var reader: Task<Void, Never>?
  private var owner: DesktopSessionIdentity?
  private var ready = false

  // A macOS accessory cannot display an application menu. Transfer the
  // regular activation policy over the same pipe as the window, always
  // releasing it before granting it to the other process.
  private var chatMenu = false

  private func giveMenuToChat(_ writer: FileHandle) throws {
    guard !chatMenu else { return }
    // Reopening before the native-menu reply can leave us in accessory mode.
    // AppKit returns false in that case. The chat still needs the handoff.
    NSApp.setActivationPolicy(.accessory)
    try writer.write(contentsOf: Data("chat-menu\n".utf8))
    chatMenu = true
  }

  func nativeDidActivate() {
    guard chatMenu, let input else { return }
    do {
      try input.write(contentsOf: Data("native-menu\n".utf8))
      chatMenu = false
    } catch {
      // The process termination handler restores the host's Dock entry.
      stop()
    }
  }

  struct Computer: Encodable, Equatable {
    let name: String
    let version: String
    let connectionId: String?
    let status: String
    let permissionsReady: Bool
    let chromeAvailable: Bool
    let chromeProfiles: Int
    let computersAvailable: Bool
    let supportsLocalTerminal = true
    let supportsAgentViewer = true
    let supportsTerminalSession = true
    let supportsInWindowSettings = true
    let canCheckForUpdates: Bool
    let availableUpdateVersion: String?
    let busy: Bool
    let access: String?
    let settings: Settings
  }

  struct Settings: Encodable, Equatable {
    let keepAwake: Bool
    let accessibility: Bool
    let screenRecording: Bool
    let accessUpdating: Bool
    let accessError: String?
    let profiles: [ChromeProfile]
    let chromeNotice: String?
    let email: String
    let workspace: String
  }

  private var lastComputer: Computer?
  private var wantsSettings = false

  func update(_ computer: Computer) {
    guard ready, let input, lastComputer != computer else { return }
    do {
      let data = try JSONEncoder().encode(["computer": computer])
      try input.write(contentsOf: data + Data([10]))
      lastComputer = computer
    } catch {
      // EOF on the event pipe also retires a failed helper.
    }
  }

  func resumeConnector(_ result: DesktopConnectorReturn) {
    guard ready, let input,
      let data = try? JSONEncoder().encode(["connectorReturn": result])
    else { return }
    try? input.write(contentsOf: data + Data([10]))
  }

  func showThread(_ id: String) {
    guard ready, let input, UUID(uuidString: id) != nil,
      let data = try? JSONEncoder().encode(["threadId": id])
    else { return }
    do {
      try giveMenuToChat(input)
      try input.write(contentsOf: data + Data("\nshow\n".utf8))
    } catch {
      stop()
    }
  }

  private struct Handoff: Encodable {
    let previewCredential: String?
    let usePreviewGateway: Bool
    let destination: URL
    let transfer: URL?
    let userId: String
    let orgId: String
  }

  private static func process(commands: Pipe, events: Pipe) -> Process {
    let process = Process()
    process.executableURL = Bundle.main.bundleURL.appendingPathComponent(
      "Contents/Helpers/Okou Chat.app/Contents/MacOS/Electron")
    process.standardInput = commands
    process.standardOutput = events
    process.standardError = FileHandle.nullDevice
    process.environment = ProcessInfo.processInfo.environment.filter {
      ["HOME", "USER", "LOGNAME", "TMPDIR", "LANG", "PATH"].contains($0.key)
    }
    return process
  }

  static func smokeTest() throws {
    // The host starts as an accessory, just as it is during a pending handoff.
    let handoff = Pipe()
    let chat = DesktopChat(previewCredential: nil, usePreviewGateway: false)
    try chat.giveMenuToChat(handoff.fileHandleForWriting)
    try handoff.fileHandleForWriting.close()
    guard try handoff.fileHandleForReading.readToEnd() == Data("chat-menu\n".utf8) else {
      throw DesktopFailure("invalid_package", "Chat menu handoff failed")
    }

    let commands = Pipe()
    let events = Pipe()
    let process = Self.process(commands: commands, events: events)
    process.arguments = ["--smoke-test"]
    try process.run()
    process.waitUntilExit()
    let result = try events.fileHandleForReading.readToEnd()
    guard process.terminationStatus == 0, result == Data("smoke-ok\n".utf8) else {
      throw DesktopFailure("invalid_package", "Chat renderer failed its startup test")
    }
  }

  func open(
    identity: DesktopSessionIdentity, destination: URL, session: DesktopSessionCoordinator,
    preferences: Preferences, settings: Bool, onRequest: @escaping (DesktopChatRequest) -> Void,
    onOpened: @escaping () -> Void, onFailure: @escaping () -> Void,
    allowSessionRetry: Bool = true
  ) {
    @MainActor func fail() {
      stop()
      if session.validateChatSession(identity) { onFailure() }
    }

    @MainActor func recoverSession(allowTransfer: Bool) {
      let pendingSettings = wantsSettings
      // Retire the old pipe first. Opening another window or signing out cancels recovery.
      stop()
      reader = Task {
        switch await session.recoverChatSession(for: identity, allowRetry: allowTransfer) {
        case .ignore: return
        case .showFailure: onFailure()
        case .reopen:
          open(
            identity: identity, destination: destination, session: session,
            preferences: preferences, settings: pendingSettings, onRequest: onRequest,
            onOpened: onOpened, onFailure: onFailure, allowSessionRetry: false)
        }
      }
    }

    guard let orgId = identity.organizationId, session.validateChatSession(identity) else {
      stop()
      return
    }
    if owner == identity, let input {
      guard ready else {
        if settings { wantsSettings = true }
        return
      }
      do {
        try giveMenuToChat(input)
        try input.write(contentsOf: Data((settings ? "settings\n" : "show\n").utf8))
        onOpened()
      } catch {
        fail()
      }
      return
    }
    stop()
    let commands = Pipe()
    let events = Pipe()
    let process = Self.process(commands: commands, events: events)
    process.terminationHandler = { [weak self] finished in
      Task { @MainActor in
        guard let self, self.child == nil || self.child === finished else { return }
        if NSApp.activationPolicy() != .regular { NSApp.setActivationPolicy(.regular) }
      }
    }
    let writer = commands.fileHandleForWriting
    do {
      guard fcntl(writer.fileDescriptor, F_SETNOSIGPIPE, 1) != -1 else {
        fail()
        return
      }
      try process.run()
    } catch {
      fail()
      return
    }
    wantsSettings = settings
    child = process
    input = writer
    owner = identity
    let resume = allowSessionRetry && preferences.canResumeChat(for: identity)
    reader = Task {
      do {
        var sent = false
        readEvents: for try await line in events.fileHandleForReading.bytes.lines {
          guard child === process else { return }
          if line == "quit-okou" {
            // A local quit is independent of session expiry. Enter AppKit from
            // the run loop so its termination loop can await the host shutdown.
            stop()
            RunLoop.main.perform(inModes: [.common]) {
              MainActor.assumeIsolated { NSApp.terminate(nil) }
            }
            return
          }
          guard session.validateChatSession(identity) else { break }
          switch line {
          case "prepare" where !sent:
            var transfer: URL?
            if !resume {
              do {
                let link = try await Clerk.shared.auth.prepareSessionTransfer(
                  destination: destination, presentation: .webView)
                transfer = link.url
              } catch {
                if child === process { recoverSession(allowTransfer: false) }
                return
              }
              guard child === process, session.validateChatSession(identity) else { break readEvents }
            }
            let message = Handoff(
              previewCredential: previewCredential, usePreviewGateway: usePreviewGateway,
              destination: destination, transfer: transfer, userId: identity.userId, orgId: orgId)
            try writer.write(contentsOf: JSONEncoder().encode(message) + Data([10]))
            sent = true
          case "ready" where sent && !ready:
            if !resume { try? preferences.setChatSession(identity) }
            ready = true
            onOpened()
            try giveMenuToChat(writer)
            try writer.write(contentsOf: Data((wantsSettings ? "settings\n" : "show\n").utf8))
            wantsSettings = false
          case "focus" where ready && !NSApp.isActive:
            try giveMenuToChat(writer)
          case "native-menu" where ready && !chatMenu:
            NSApp.setActivationPolicy(.regular)
          case "auth-failed":
            try? preferences.setChatSession(nil)
            recoverSession(allowTransfer: allowSessionRetry && (resume || ready))
            return
          case "failed":
            fail()
            return
          default:
            if ready, let request = DesktopChatRequest.parse(line) {
              if let current = request.currentOrgId, current != orgId { continue }
              onRequest(request)
            }
          }
        }
      } catch {
        // Neither the transfer URL nor errors containing it belong in logs or UI.
      }
      guard child === process else { return }
      fail()
    }
  }

  func stop() {
    chatMenu = false
    wantsSettings = false
    lastComputer = nil
    owner = nil
    ready = false
    reader?.cancel()
    reader = nil
    try? input?.close()
    input = nil
    if let process = child {
      Task {
        try? await Task.sleep(for: .seconds(2))
        if process.isRunning { process.terminate() }
      }
    }
    child = nil
  }
}
