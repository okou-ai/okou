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

  func open(identity: DesktopSessionIdentity, model: DesktopModel) {
    if self.identity == identity {
      if let input {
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
          origin: model.configuration.platformUrl, identity: identity, ticket: ticket)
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

  private func launch(origin: URL, identity: DesktopSessionIdentity, ticket: String) throws
    -> FileHandle
  {
    let process = Process()
    let commands = Pipe()
    let events = Pipe()
    process.executableURL = Bundle.main.bundleURL.appendingPathComponent(
      "Contents/Helpers/Okou Chat.app/Contents/MacOS/Electron")
    process.standardInput = commands
    process.standardOutput = events
    process.standardError = FileHandle.nullDevice
    process.environment = ProcessInfo.processInfo.environment.filter {
      ["HOME", "USER", "LOGNAME", "TMPDIR", "LANG", "PATH"].contains($0.key)
    }
    let boot = try JSONEncoder().encode([
      "origin": origin.absoluteString, "ticket": ticket,
      "userId": identity.userId, "orgId": identity.organizationId ?? "",
    ])
    let writer = commands.fileHandleForWriting
    guard fcntl(writer.fileDescriptor, F_SETNOSIGPIPE, 1) != -1 else {
      throw DesktopFailure("pipe_error", "Unable to initialize Desktop chat")
    }
    try process.run()
    child = process
    input = writer
    try writer.write(contentsOf: boot + Data([10]))
    return events.fileHandleForReading
  }

  private func receive(_ line: String) {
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
    stop()
    onEvent?(.failed)
  }

  func stop() {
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
