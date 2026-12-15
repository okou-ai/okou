import ClerkKit
import Darwin
import Foundation
import OkouCore

/// Owns one sandboxed Web window. Identity changes retire both the child and
/// its in-memory browser session, even while a ticket request is in flight.
@MainActor
final class DesktopChat {
  enum Event: String {
    case ready, visible, hidden, controls, signOut, workspace, quit, failed
  }

  var onEvent: ((Event) -> Void)?
  private(set) var identity: DesktopSessionIdentity?
  private(set) var isVisible = false
  private var safeToRestart = false
  var blocksUpdate: Bool { identity != nil && (isVisible || !safeToRestart) }

  private var child: Process?
  private var input: FileHandle?
  private var reader: Task<Void, Never>?
  private var timeout: Task<Void, Never>?
  private var generation = 0
  private var launchedAt = Date.distantPast
  private var receipt: DesktopChatSessionReceipt?

  func open(identity: DesktopSessionIdentity, model: DesktopModel) {
    if self.identity == identity {
      if let input {
        safeToRestart = false
        do {
          try input.write(contentsOf: Data("show\n".utf8))
        } catch { fail() }
      }
      return
    }
    stop()
    self.identity = identity
    let expected = generation
    timeout = Task {
      do { try await Task.sleep(for: .seconds(45)) } catch { return }
      if generation == expected { fail() }
    }
    reader = Task {
      do {
        let ticket = try await model.chatTicket(for: identity)
        guard generation == expected, identity == model.chatIdentity else { return }
        let output = try launch(
          configuration: model.configuration, identity: identity, ticket: ticket)
        for try await line in output.bytes.lines {
          guard generation == expected else { return }
          receive(line)
        }
      } catch {
        // Errors from the child and account services can contain credentials.
        // Report a single fixed failure to the native window.
      }
      if generation == expected { fail() }
    }
  }

  private func makeProcess(commands: Pipe, events: Pipe) -> Process {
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

  /// Run the packaged executable, Chromium sandbox and isolated preload
  /// without connecting to Clerk or loading any remote content.
  func smokeTest() throws {
    let commands = Pipe()
    let events = Pipe()
    let process = makeProcess(commands: commands, events: events)
    process.arguments = ["--smoke-test"]
    try process.run()
    try commands.fileHandleForWriting.write(contentsOf: Data("{}\n".utf8))
    process.waitUntilExit()
    let result = try events.fileHandleForReading.readToEnd()
    guard process.terminationStatus == 0, result == Data("smoke-ok\n".utf8) else {
      throw DesktopFailure("invalid_package", "Chat renderer failed its startup test")
    }
  }

  private func conversationKey(_ identity: DesktopSessionIdentity) -> String {
    "chat.thread.\(identity.userId).\(identity.organizationId ?? "")"
  }

  private func launch(
    configuration: DesktopConfiguration, identity: DesktopSessionIdentity, ticket: String
  ) throws
    -> FileHandle
  {
    let commands = Pipe()
    let events = Pipe()
    let process = makeProcess(commands: commands, events: events)
    var payload = [
      "origin": configuration.platformUrl.absoluteString, "ticket": ticket,
      "userId": identity.userId, "orgId": identity.organizationId ?? "",
    ]
    payload["previewAccess"] = configuration.previewAccess
    payload["thread"] = UserDefaults.standard.string(forKey: conversationKey(identity))
    let boot = try JSONEncoder().encode(payload)
    let writer = commands.fileHandleForWriting
    guard fcntl(writer.fileDescriptor, F_SETNOSIGPIPE, 1) != -1 else {
      throw DesktopFailure("pipe_error", "Unable to initialize Desktop chat")
    }
    launchedAt = Date()
    try process.run()
    child = process
    input = writer
    try writer.write(contentsOf: boot + Data([10]))
    return events.fileHandleForReading
  }

  private func receive(_ line: String) {
    if line.hasPrefix("session "), receipt == nil, !isVisible {
      receipt = DesktopChatSessionReceipt(digest: String(line.dropFirst(8)), launchedAt: launchedAt)
      return
    }
    if let identity, line.hasPrefix("thread ") {
      let id = String(line.dropFirst(7))
      if id == "-" || UUID(uuidString: id) != nil {
        UserDefaults.standard.set(id == "-" ? nil : id, forKey: conversationKey(identity))
      }
      return
    }
    switch line {
    case "safe":
      safeToRestart = true
      if !isVisible { onEvent?(.hidden) }
    case "busy": safeToRestart = false
    default:
      guard let event = Event(rawValue: line) else { return }
      switch event {
      case .ready:
        timeout?.cancel()
        isVisible = true
      case .visible: isVisible = true
      case .hidden: isVisible = false
      case .failed:
        fail()
        return
      default: break
      }
      onEvent?(event)
    }
  }

  private func fail() {
    if let receipt, let owner = identity {
      Task { await Self.revokeAfterCrash(receipt: receipt, owner: owner) }
    }
    stop()
    onEvent?(.failed)
  }

  private static func revokeAfterCrash(
    receipt: DesktopChatSessionReceipt, owner: DesktopSessionIdentity
  ) async {
    guard let user = Clerk.shared.user, user.id == owner.userId,
      Clerk.shared.session?.id == owner.sessionId,
      let sessions = try? await user.getSessions(),
      let web = sessions.first(where: { session in
        session.status == .active
          && receipt.matches(
            owner: owner, sessionId: session.id, organizationId: session.lastActiveOrganizationId,
            browser: session.latestActivity?.browserName, createdAt: session.createdAt)
      }),
      Clerk.shared.session?.id == owner.sessionId
    else { return }
    _ = try? await Clerk.shared.auth.revokeSession(web)
  }

  func stop() {
    receipt = nil
    generation += 1
    identity = nil
    reader?.cancel()
    reader = nil
    timeout?.cancel()
    timeout = nil
    try? input?.close()
    input = nil
    if let process = child {
      // EOF requests Web sign-out. Bound the lifetime of an unresponsive child.
      Task {
        try? await Task.sleep(for: .seconds(3))
        if process.isRunning { process.terminate() }
      }
    }
    child = nil
    isVisible = false
    safeToRestart = false
  }
}
