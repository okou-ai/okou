import Darwin
import Foundation
import XCTest

@testable import OkouCore

final class DesktopInstanceLockTests: XCTestCase {
  func testLockIsCloseOnExecAndCanBeAcquiredAgainAfterRelease() throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    let url = directory.appendingPathComponent("native-desktop.lock")

    do {
      let descriptor = try DesktopInstanceLock.acquire(at: url)
      defer { close(descriptor) }
      let flags = fcntl(descriptor, F_GETFD)
      XCTAssertNotEqual(flags, -1)
      XCTAssertNotEqual(flags & FD_CLOEXEC, 0)

      XCTAssertThrowsError(try close(DesktopInstanceLock.acquire(at: url))) { error in
        XCTAssertEqual((error as? DesktopFailure)?.code, "already_running")
      }
    }

    let reopened = try DesktopInstanceLock.acquire(at: url)
    close(reopened)
  }

  func testOpenFailureReportsTheOperationAndPOSIXError() throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)

    XCTAssertThrowsError(try close(DesktopInstanceLock.acquire(at: directory))) { error in
      let failure = error as? DesktopFailure
      XCTAssertEqual(failure?.code, "startup_lock_failed")
      XCTAssertTrue(failure?.message.contains("Unable to open") == true)
      XCTAssertTrue(failure?.message.contains("errno \(EISDIR)") == true)
    }
  }
}
