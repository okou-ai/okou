import Foundation
import XCTest

@testable import OkouCore

/// `touch` stands in for `open`, so an opened "bundle" is a marker file that now exists.
private let touch = URL(fileURLWithPath: "/usr/bin/touch")

final class DesktopRelaunchTests: XCTestCase {
  func testOpensOnlyAfterEveryListedProcessExits() throws {
    // Each order leaves one listed process running while the other has exited, so the shell has
    // to wait for the process in either position.
    for exitOrder in [[0, 1], [1, 0]] {
      let marker = try temporaryDirectory().appendingPathComponent("opened")
      let processes = try [sleeper(), sleeper()]
      defer { processes.forEach(stop) }
      let relaunch = try DesktopRelaunch.open(
        marker, afterExitOf: processes.map(\.processIdentifier), timeout: .seconds(60),
        opener: touch)
      defer { stop(relaunch) }

      stop(processes[exitOrder[0]])
      XCTAssertTrue(processes[exitOrder[1]].isRunning)
      XCTAssertTrue(relaunch.isRunning, "exit order \(exitOrder)")
      XCTAssertFalse(FileManager.default.fileExists(atPath: marker.path), "exit order \(exitOrder)")

      stop(processes[exitOrder[1]])
      relaunch.waitUntilExit()
      XCTAssertEqual(relaunch.terminationStatus, 0, "exit order \(exitOrder)")
      XCTAssertTrue(FileManager.default.fileExists(atPath: marker.path), "exit order \(exitOrder)")
    }
  }

  func testGivesUpWithoutOpeningOnceTheTimeoutElapses() throws {
    let marker = try temporaryDirectory().appendingPathComponent("opened")
    let running = try sleeper()
    defer { stop(running) }
    let relaunch = try DesktopRelaunch.open(
      marker, afterExitOf: [running.processIdentifier], timeout: .seconds(1), opener: touch)
    defer { stop(relaunch) }

    relaunch.waitUntilExit()
    XCTAssertEqual(relaunch.terminationStatus, 1)
    XCTAssertTrue(running.isRunning)
    XCTAssertFalse(FileManager.default.fileExists(atPath: marker.path))
  }

  private func temporaryDirectory() throws -> URL {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(
      UUID().uuidString)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
    return directory
  }
}

private func sleeper() throws -> Process {
  let process = Process()
  process.executableURL = URL(fileURLWithPath: "/bin/sleep")
  process.arguments = ["120"]
  try process.run()
  return process
}

private func stop(_ process: Process) {
  if process.isRunning { process.terminate() }
  process.waitUntilExit()
}
