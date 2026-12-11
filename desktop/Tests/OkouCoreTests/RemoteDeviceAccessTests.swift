import Foundation
import XCTest

@testable import OkouCore

final class RemoteDeviceAccessTests: XCTestCase {
  func testFormatRemainingUsesCalmAdaptiveUnits() {
    XCTAssertNil(RemoteDeviceAccessState.formatRemaining(0))
    XCTAssertNil(RemoteDeviceAccessState.formatRemaining(-10))
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(1), "<1m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(59.9), "<1m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(60), "1m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(54 * 60), "54m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(3599), "1h")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(3600), "1h")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(3594), "59m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(84 * 60), "1h 24m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(2 * 3600 - 1), "2h")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(24 * 3600), "24h")
  }

  func testPhaseMenuBarAndMenuTitlesAcrossStates() {
    let now = Date(timeIntervalSince1970: 1_700_000_000)

    let off = RemoteDeviceAccessState(
      deviceId: "dev-1", displayName: "lisa", accessAllowed: false, accessExpiresAt: nil)
    XCTAssertEqual(off.phase(at: now), .off)
    XCTAssertNil(off.menuBarTitle(at: now))
    XCTAssertEqual(off.menuItemTitle(at: now), "Access off")
    XCTAssertNil(off.nextRefreshDelay(at: now))

    let always = RemoteDeviceAccessState(
      deviceId: "dev-1", displayName: "lisa", accessAllowed: true, accessExpiresAt: nil)
    XCTAssertEqual(always.phase(at: now), .always)
    XCTAssertNil(always.menuBarTitle(at: now))
    XCTAssertEqual(always.menuItemTitle(at: now), "Access allowed · Always")
    XCTAssertNil(always.nextRefreshDelay(at: now))

    let timed = RemoteDeviceAccessState(
      deviceId: "dev-1", displayName: "lisa", accessAllowed: true,
      accessExpiresAt: now.addingTimeInterval(84 * 60))
    XCTAssertEqual(timed.menuBarTitle(at: now), "1h 24m")
    XCTAssertEqual(timed.menuItemTitle(at: now), "Access allowed · 1h 24m")

    let expired = RemoteDeviceAccessState(
      deviceId: "dev-1", displayName: "lisa", accessAllowed: true,
      accessExpiresAt: now.addingTimeInterval(-1))
    XCTAssertEqual(expired.phase(at: now), .off)
    XCTAssertNil(expired.menuBarTitle(at: now))
    XCTAssertEqual(expired.menuItemTitle(at: now), "Access off")

    let hour = RemoteDeviceAccessOption.hours1
    XCTAssertEqual(hour.menuActionTitle(currentlyOpen: false), "Allow for 1h")
    XCTAssertEqual(hour.menuActionTitle(currentlyOpen: true), "Extend to 1h")
    let revoke = RemoteDeviceAccessOption.off
    XCTAssertEqual(revoke.menuActionTitle(currentlyOpen: true), "Ask next time")
    XCTAssertEqual(revoke.shortLabel, "Ask next time")
  }

  func testNextRefreshDelayAdvancesToEachBoundaryAndExpiry() throws {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let state = RemoteDeviceAccessState(
      deviceId: "dev-1", displayName: "lisa", accessAllowed: true,
      accessExpiresAt: now.addingTimeInterval(3600))

    // Starts at "1h", transitions to "59m" after the 5s grace window.
    let firstDelay = try XCTUnwrap(state.nextRefreshDelay(at: now))
    XCTAssertEqual(firstDelay, 5.1, accuracy: 0.05)
    let afterFirst = now.addingTimeInterval(firstDelay)
    XCTAssertEqual(state.menuBarTitle(at: afterFirst), "59m")

    // Final minute wakes immediately after expiry to transition to .off.
    let nearExpiry = now.addingTimeInterval(3600 - 30)
    XCTAssertEqual(state.menuBarTitle(at: nearExpiry), "<1m")
    let finalDelay = try XCTUnwrap(state.nextRefreshDelay(at: nearExpiry))
    XCTAssertEqual(finalDelay, 30.1, accuracy: 0.05)
    XCTAssertEqual(state.phase(at: nearExpiry.addingTimeInterval(finalDelay)), .off)
  }

  func testOptionRequestBodiesMatchRemoteDeviceAccessContract() throws {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    XCTAssertEqual(
      RemoteDeviceAccessOption.hours1.requestBody(now: now),
      .object(["mode": .string("for"), "hours": .number(1)]))
    XCTAssertEqual(
      RemoteDeviceAccessOption.hours24.requestBody(now: now),
      .object(["mode": .string("for"), "hours": .number(24)]))
    XCTAssertEqual(
      RemoteDeviceAccessOption.always.requestBody(now: now),
      .object(["mode": .string("always")]))
    XCTAssertEqual(
      RemoteDeviceAccessOption.off.requestBody(now: now),
      .object(["mode": .string("denied")]))

    let twoHours = RemoteDeviceAccessOption.hours2.requestBody(now: now)
    XCTAssertEqual(twoHours["mode"].string, "until")
    let expiresAt = try XCTUnwrap(twoHours["expiresAt"].string)
    let parsed = try XCTUnwrap(RemoteDeviceAccessState.parseISO8601(expiresAt))
    XCTAssertEqual(parsed.timeIntervalSince(now), 2 * 3600, accuracy: 1)
  }

  func testDirectoryLookupMatchesDesktopHostConnection() {
    let directory = RemoteDeviceDirectory(devices: [
      .init(
        id: "dev-ssh", displayName: "box", accessAllowed: true, accessExpiresAt: nil,
        connections: [
          .init(
            id: "host-1", kind: .ssh, displayName: "ssh", lastSeenAt: nil, sshDependencyIds: [])
        ]),
      .init(
        id: "dev-mac", displayName: "lisa", accessAllowed: true,
        accessExpiresAt: "2026-12-10T15:00:00.000Z",
        connections: [
          .init(
            id: "host-1", kind: .desktop, displayName: "lisa", lastSeenAt: nil,
            sshDependencyIds: [])
        ]),
    ])

    let found = RemoteDeviceAccessState.from(directory: directory, hostId: "host-1")
    XCTAssertEqual(found?.deviceId, "dev-mac")
    XCTAssertEqual(found?.displayName, "lisa")
    XCTAssertEqual(found?.accessAllowed, true)
    XCTAssertNotNil(found?.accessExpiresAt)
    XCTAssertNil(RemoteDeviceAccessState.from(directory: directory, hostId: "host-missing"))
  }
}
