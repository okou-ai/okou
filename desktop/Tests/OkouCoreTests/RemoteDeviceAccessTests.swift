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

  func testPartialControlIsNotShownAsAllowed() {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let expiry = RemoteDeviceAccessState.formatISO8601(now.addingTimeInterval(30))
    let commands = ServicePolicy(service: .exec, action: .allow, expiresAt: expiry)
    let files = ServicePolicy(service: .fs, action: .deny, expiresAt: nil)
    let state = RemoteDeviceAccessState(
      deviceId: "mac", displayName: "Mac", accessAllowed: true, accessExpiresAt: nil,
      services: [commands, files, .init(service: .desktop, action: .ask, expiresAt: nil)])
    XCTAssertEqual(state.menuItemTitle(at: now), "Agent access · Access still active")
    XCTAssertEqual(state.menuBarTitle(at: now), "<1m")
    let expired = now.addingTimeInterval(30)
    XCTAssertEqual(state.phase(at: expired), .off)
    XCTAssertEqual(state.menuItemTitle(at: expired), "Agent access · Blocked")
  }

  func testTrayFollowsActiveControlDeadlinesWithoutCountingForward() {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let state = RemoteDeviceAccessState(
      deviceId: "mac", displayName: "Mac", accessAllowed: true, accessExpiresAt: nil,
      services: [
        .init(service: .exec, action: .allow, expiresAt: nil),
        .init(service: .fs, action: .allow,
              expiresAt: RemoteDeviceAccessState.formatISO8601(now.addingTimeInterval(3600))),
        .init(service: .forward, action: .allow,
              expiresAt: RemoteDeviceAccessState.formatISO8601(now.addingTimeInterval(60))),
      ])
    XCTAssertEqual(state.menuBarTitle(at: now), "1h")
    XCTAssertEqual(state.menuBarTitle(at: now.addingTimeInterval(60)), "59m")
    XCTAssertEqual(state.phase(at: now.addingTimeInterval(3600)), .always)
    XCTAssertEqual(state.accessLabel(at: now.addingTimeInterval(3600)), "Access still active")
  }

  func testForwardAloneDoesNotLightTheTrayOrEnableControl() {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let state = RemoteDeviceAccessState(
      deviceId: "mac", displayName: "Mac", accessAllowed: true, accessExpiresAt: nil,
      services: [
        .init(service: .exec, action: .ask, expiresAt: nil),
        .init(service: .forward, action: .allow, expiresAt: nil),
      ])
    XCTAssertEqual(state.accessTarget, .control)
    XCTAssertEqual(state.menuItemTitle(at: now), "Agent access · Ask every time")
    XCTAssertEqual(state.phase(at: now), .off)
  }

  func testServiceChangesUseOnlyTheSelectedServiceAndDuration() {
    XCTAssertEqual(ServiceAccessOption.week.requestBody(for: .forward),
      .object(["service": .string("forward"), "action": .string("allow"), "expiresIn": .string("7d")]))
    XCTAssertEqual(ServiceAccessOption.ask.requestBody(for: .desktop),
      .object(["service": .string("desktop"), "action": .string("ask")]))
  }

  func testUnifiedAccessUsesOneMenuAndOneDeadline() throws {
    let json = """
      {"devices":[{"id":"mac","displayName":"Mac","accessAllowed":true,"accessExpiresAt":"2030-01-01T00:00:00Z",
      "unifiedAccess":true,
      "connections":[{"id":"mac","kind":"desktop","displayName":"Mac","lastSeenAt":null,"sshDependencyIds":[]}],
      "services":[{"service":"exec","action":"allow","expiresAt":"2030-01-01T00:00:00Z"},
      {"service":"fs","action":"allow","expiresAt":"2030-01-01T00:00:00Z"}],
      "resourcePolicy":{"action":"allow","expiresAt":"2030-01-01T00:00:00Z"}}]}
      """
    let directory = try JSONDecoder().decode(RemoteDeviceDirectory.self, from: Data(json.utf8))
    let state = try XCTUnwrap(RemoteDeviceAccessState.from(directory: directory, hostId: "mac"))
    let expiry = try XCTUnwrap(state.accessExpiresAt)
    XCTAssertEqual(state.services?.map(\.service), [.mac])
    XCTAssertEqual(state.menuBarTitle(at: expiry.addingTimeInterval(-30)), "<1m")
    XCTAssertEqual(state.menuItemTitle(at: expiry), "Agent access · Ask every time")
    XCTAssertEqual(ServiceAccessOption.week.requestBody(for: .mac),
      .object(["service": .string("mac"), "action": .string("allow"), "expiresIn": .string("7d")]))
  }

  func testTeamLimitFiltersTheComputerMenuWithoutRemovingRevocation() throws {
    let json = """
      {"devices":[{"id":"mac","displayName":"Mac","accessAllowed":false,"accessExpiresAt":null,
      "accessDurations":["1h","24h","7d","14d"],
      "connections":[{"id":"mac","kind":"desktop","displayName":"Mac","lastSeenAt":null,"sshDependencyIds":[]}],
      "services":[{"service":"exec","action":"ask","expiresAt":null}]}]}
      """
    let directory = try JSONDecoder().decode(RemoteDeviceDirectory.self, from: Data(json.utf8))
    let state = try XCTUnwrap(RemoteDeviceAccessState.from(directory: directory, hostId: "mac"))
    XCTAssertEqual(state.serviceOptions, [.ask, .hour, .day, .week, .twoWeeks, .deny])
    XCTAssertEqual(ServiceAccessOption.twoWeeks.requestBody(for: .control),
      .object(["service": .string("control"), "action": .string("allow"), "expiresIn": .string("14d")]))
  }

  func testBatchAccessKeepsIndividualDeadlinesAndDenials() throws {
    let json = """
      {"devices":[{"id":"mac","displayName":"Mac","accessAllowed":true,"accessExpiresAt":null,
      "batchAccess":true,
      "connections":[{"id":"mac","kind":"desktop","displayName":"Mac","lastSeenAt":null,"sshDependencyIds":[]}],
      "services":[{"service":"exec","action":"allow","expiresAt":"2030-01-01T00:00:00Z"},
      {"service":"fs","action":"deny","expiresAt":null}],
      "resourcePolicy":{"action":"allow","expiresAt":null}}]}
      """
    let directory = try JSONDecoder().decode(RemoteDeviceDirectory.self, from: Data(json.utf8))
    let state = try XCTUnwrap(RemoteDeviceAccessState.from(directory: directory, hostId: "mac"))
    let expiry = try XCTUnwrap(RemoteDeviceAccessState.parseISO8601("2030-01-01T00:00:00Z"))
    XCTAssertEqual(state.menuItemTitle(at: expiry.addingTimeInterval(-60)), "Agent access · Access still active")
    XCTAssertEqual(state.accessLabel(at: expiry), "Access still active")
    XCTAssertEqual(ServiceAccessOption.deny.requestBody(for: .fs),
      .object(["service": .string("fs"), "action": .string("deny")]))
    XCTAssertEqual(ServiceAccessOption.hour.requestBody(for: .control),
      .object(["service": .string("control"), "action": .string("allow"), "expiresIn": .string("1h")]))
  }

  func testResourcePolicyIsIndependentOfFileAccess() throws {
    let json = """
      {"devices":[{"id":"mac","displayName":"Mac","accessAllowed":true,"accessExpiresAt":null,
      "connections":[{"id":"mac","kind":"desktop","displayName":"Mac","lastSeenAt":null,"sshDependencyIds":[]}],
      "services":[{"service":"fs","action":"allow","expiresAt":null}],
      "resourcePolicy":{"action":"deny","expiresAt":null}}]}
      """
    let directory = try JSONDecoder().decode(RemoteDeviceDirectory.self, from: Data(json.utf8))
    let state = try XCTUnwrap(RemoteDeviceAccessState.from(directory: directory, hostId: "mac"))
    XCTAssertEqual(
      state.services,
      [
        ServicePolicy(service: .fs, action: .allow, expiresAt: nil),
        ServicePolicy(service: .resources, action: .deny, expiresAt: nil),
      ])
  }

  func testDirectoryLookupMatchesDesktopHostConnection() {
    let directory = RemoteDeviceDirectory(devices: [
      .init(
        id: "dev-unknown", displayName: "box", accessAllowed: true, accessExpiresAt: nil,
        connections: [
          .init(
            id: "host-1", kind: .init(rawValue: "unknown"), displayName: "box", lastSeenAt: nil,
            sshDependencyIds: [])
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
