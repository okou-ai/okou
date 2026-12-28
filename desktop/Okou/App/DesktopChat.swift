import ClerkKit
import Darwin
import Foundation
import OkouCore

/// One private pipe per signed-in window. Closing the pipe retires the
/// Chromium process and its nonpersistent session, including during startup.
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
  private var timeout: Task<Void, Never>?
  private var owner: DesktopSessionIdentity?
  private var ready = false

  private struct Handoff: Encodable {
    let previewCredential: String?
    let usePreviewGateway: Bool
    let destination: URL
    let transfer: URL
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
    identity: DesktopSessionIdentity, destination: URL, source: ClerkSessionSource,
    onOpened: @escaping () -> Void, onFailure: @escaping () -> Void
  ) {
    @MainActor func stillSignedIn() -> Bool {
      let snapshot = source.snapshot
      return snapshot.active && snapshot.identity == identity
    }
    guard let orgId = identity.organizationId, stillSignedIn() else {
      stop()
      onFailure()
      return
    }
    if owner == identity, let input {
      guard ready else { return }
      do {
        try input.write(contentsOf: Data("show\n".utf8))
        onOpened()
      } catch {
        stop()
        onFailure()
      }
      return
    }
    stop()
    let commands = Pipe()
    let events = Pipe()
    let process = Self.process(commands: commands, events: events)
    let writer = commands.fileHandleForWriting
    do {
      guard fcntl(writer.fileDescriptor, F_SETNOSIGPIPE, 1) != -1 else {
        onFailure()
        return
      }
      try process.run()
    } catch {
      onFailure()
      return
    }
    child = process
    input = writer
    owner = identity
    timeout = Task {
      do { try await Task.sleep(for: .seconds(60)) } catch { return }
      guard child === process, !ready else { return }
      stop()
      onFailure()
    }
    reader = Task {
      do {
        var sent = false
        readEvents: for try await line in events.fileHandleForReading.bytes.lines {
          guard child === process else { return }
          guard stillSignedIn() else { break }
          switch line {
          case "prepare" where !sent:
            let transfer = try await Clerk.shared.auth.prepareSessionTransfer(
              destination: destination, presentation: .webView)
            guard child === process, stillSignedIn() else { break readEvents }
            let message = Handoff(
              previewCredential: previewCredential, usePreviewGateway: usePreviewGateway,
              destination: destination, transfer: transfer.url, userId: identity.userId, orgId: orgId)
            try writer.write(contentsOf: JSONEncoder().encode(message) + Data([10]))
            sent = true
          case "ready" where sent && !ready:
            timeout?.cancel()
            ready = true
            try writer.write(contentsOf: Data("show\n".utf8))
            onOpened()
          case "closed":
            stop()
            return
          case "failed":
            stop()
            onFailure()
            return
          default: continue
          }
        }
      } catch {
        // Neither the transfer URL nor errors containing it belong in logs or UI.
      }
      guard child === process else { return }
      stop()
      onFailure()
    }
  }

  func stop() {
    owner = nil
    ready = false
    timeout?.cancel()
    timeout = nil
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
